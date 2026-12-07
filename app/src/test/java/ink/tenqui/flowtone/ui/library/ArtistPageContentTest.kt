package ink.tenqui.flowtone.ui.library

import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import ink.tenqui.flowtone.core.online.ArtistMetadata
import ink.tenqui.flowtone.data.online.DefaultArtistAlbumsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistAlbumsPreviewCount
import ink.tenqui.flowtone.data.online.DefaultArtistPlaylistsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistPlaylistsPreviewCount
import ink.tenqui.flowtone.data.online.DefaultArtistSongsPageSize
import ink.tenqui.flowtone.data.online.DefaultArtistSongsPreviewCount
import ink.tenqui.flowtone.data.online.MaxProviderCollectionPageSize
import ink.tenqui.flowtone.data.online.MinProviderCollectionPageSize
import ink.tenqui.flowtone.ui.components.PageMotion
import ink.tenqui.flowtone.ui.components.PageTransitionPhase
import ink.tenqui.flowtone.ui.components.pageElementVisualState
import ink.tenqui.flowtone.ui.components.shouldTriggerEntityPaginationLoadMore
import ink.tenqui.flowtone.viewmodel.ProviderCatalogLoadState
import ink.tenqui.flowtone.viewmodel.ProviderPaginatedCollectionState
import ink.tenqui.flowtone.viewmodel.ProviderPaginationAppendState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtistPageContentTest {
    @Test
    fun artistPreviewSongMotionKeysFollowVisibleLazyOrder() {
        val songKeys = listOf("songA", "songB", "songC")
        val frozenKeys = artistPreviewSongMotionKeys(
            visibleItemKeys = listOf(
                "artist-hero",
                ArtistSongsHeaderItemKey,
                "songA",
                "songB",
                "songC"
            ),
            songKeys = songKeys
        )

        assertEquals(
            listOf(ArtistSongsHeaderItemKey, "songA", "songB", "songC"),
            frozenKeys
        )
        val header = artistPreviewItemMotionOrder(
            ArtistSongsHeaderItemKey,
            frozenKeys,
            PageTransitionPhase.Incoming
        )
        val songA = artistPreviewItemMotionOrder(
            "songA",
            frozenKeys,
            PageTransitionPhase.Incoming
        )
        val songB = artistPreviewItemMotionOrder(
            "songB",
            frozenKeys,
            PageTransitionPhase.Incoming
        )
        assertTrue(header.visibleOrdinal < songA.visibleOrdinal)
        assertTrue(songA.visibleOrdinal < songB.visibleOrdinal)
    }

    @Test
    fun artistPreviewViewportStartingAtSongDoesNotReserveHeaderOrdinal() {
        val frozenKeys = artistPreviewSongMotionKeys(
            visibleItemKeys = listOf("songA", "songB", "songC"),
            songKeys = listOf("songA", "songB", "songC")
        )

        assertEquals(listOf("songA", "songB", "songC"), frozenKeys)
        assertEquals(
            0,
            artistPreviewItemMotionOrder(
                "songA",
                frozenKeys,
                PageTransitionPhase.Incoming
            ).visibleOrdinal
        )
        assertEquals(
            1,
            artistPreviewItemMotionOrder(
                "songB",
                frozenKeys,
                PageTransitionPhase.Incoming
            ).visibleOrdinal
        )
        assertEquals(
            2,
            artistPreviewItemMotionOrder(
                "songC",
                frozenKeys,
                PageTransitionPhase.Incoming
            ).visibleOrdinal
        )
    }

    @Test
    fun artistPreviewHeaderAndFirstSongDoNotCrossDuringPageMotion() {
        val frozenKeys = listOf(ArtistSongsHeaderItemKey, "songA", "songB", "songC")

        listOf(PageTransitionPhase.Incoming, PageTransitionPhase.Outgoing).forEach { phase ->
            val header = artistPreviewItemMotionOrder(
                ArtistSongsHeaderItemKey,
                frozenKeys,
                phase
            )
            val song = artistPreviewItemMotionOrder("songA", frozenKeys, phase)
            listOf(0f, 0.15f, 0.3f, 0.5f, 0.8f, 1f).forEach { pageProgress ->
                val headerProgress = PageMotion.elementProgress(
                    pageProgress,
                    header.order,
                    header.orderCount
                )
                val songProgress = PageMotion.elementProgress(
                    pageProgress,
                    song.order,
                    song.orderCount
                )
                val headerTranslation = pageElementVisualState(
                    phase,
                    headerProgress,
                    signedOffsetYPx = 24f
                ).translationY
                val songTranslation = pageElementVisualState(
                    phase,
                    songProgress,
                    signedOffsetYPx = 24f
                ).translationY

                assertTrue(11f + songTranslation - headerTranslation >= 0f)
            }
        }
    }

    @Test
    fun providerCountsWithoutEntitiesDoNotCreateContentSections() {
        val visibility = artistPageContentVisibility(
            hasLocalContent = false,
            hasSongs = false,
            hasAlbums = false,
            hasStatistics = true
        )

        assertTrue(visibility.showStatistics)
        assertFalse(visibility.showSongs)
        assertFalse(visibility.showAlbums)
    }

    @Test
    fun providerSectionsRequireRealEntities() {
        val visibility = artistPageContentVisibility(
            hasLocalContent = false,
            hasSongs = true,
            hasAlbums = true,
            hasStatistics = false
        )

        assertTrue(visibility.showSongs)
        assertTrue(visibility.showAlbums)
    }

    @Test
    fun collaborativeAlbumMembershipUsesStableArtistIdentity() {
        assertTrue(artistMatchesAlbumSongs("A", listOf("A / B")))
        assertTrue(artistMatchesAlbumSongs("B", listOf("A / B")))
        assertTrue(artistMatchesAlbumSongs("artist a", listOf("  Artist A  ")))
        assertFalse(artistMatchesAlbumSongs("C", listOf("A / B")))
        assertFalse(artistMatchesAlbumSongs("A", emptyList()))
    }

    @Test
    fun weakMetadataCountsUseOneHorizontalRow() {
        assertEquals("18 首歌曲", artistStatisticsText(songCount = 18, albumCount = 0))
        assertEquals(
            "18 首歌曲 · 3 张专辑",
            artistStatisticsText(songCount = 18, albumCount = 3)
        )
        assertEquals(
            "0 首歌曲 · 10 张专辑",
            artistMetadataStatisticsText(songCount = 0, albumCount = 10)
        )
        assertEquals(
            "0 张专辑",
            artistMetadataStatisticsText(songCount = null, albumCount = 0)
        )
        assertNull(artistMetadataStatisticsText(songCount = null, albumCount = null))
    }

    @Test
    fun completeDestinationMetadataDoesNotNeedResolver() {
        val destination = ArtistMetadata(
            aliases = listOf("Destination Alias"),
            biography = "Destination biography",
            songCount = 12,
            albumCount = 3
        )

        assertFalse(artistMetadataNeedsResolver("Artist", destination))
    }

    @Test
    fun providerArtistMetadataNeverUsesNameOnlyResolver() {
        assertFalse(
            artistMetadataNeedsResolver(
                artistName = "Same Name",
                destinationMetadata = ArtistMetadata(biography = "Provider biography"),
                allowNameResolver = false
            )
        )
        assertFalse(
            artistMetadataNeedsResolver(
                artistName = "Same Name",
                destinationMetadata = null,
                allowNameResolver = false
            )
        )
    }

    @Test
    fun resolverCompletesMissingMetadataWithoutReplacingDestinationValues() {
        val merged = mergeArtistMetadata(
            artistName = "Artist",
            destinationMetadata = ArtistMetadata(
                aliases = listOf("Destination Alias"),
                biography = "Destination biography",
                songCount = 0
            ),
            resolverMetadata = ArtistMetadata(
                aliases = listOf("destination alias", "Resolver Alias", "Artist"),
                biography = "Resolver biography",
                songCount = 10,
                albumCount = 2
            )
        )

        assertEquals(listOf("Destination Alias", "Resolver Alias"), merged?.aliases)
        assertEquals("Destination biography", merged?.biography)
        assertEquals(0, merged?.songCount)
        assertEquals(2, merged?.albumCount)
    }

    @Test
    fun heroBackgroundHeightUsesWidthRatioWithinPhoneBounds() {
        assertEquals(260.dp, artistHeroGeometry(320.dp).backgroundHeight)
        assertEquals(260.dp, artistHeroGeometry(360.dp).backgroundHeight)
        assertEquals(288.dp, artistHeroGeometry(400.dp).backgroundHeight)
        assertEquals(320.dp, artistHeroGeometry(500.dp).backgroundHeight)
    }

    @Test
    fun cardOverlapsBackgroundAndAvatarCrossesTheCardBoundary() {
        val compact = artistHeroGeometry(360.dp)
        val regular = artistHeroGeometry(400.dp)

        assertEquals(100.dp, compact.avatarSize)
        assertEquals(104.dp, regular.avatarSize)
        assertTrue(compact.infoCardTop < compact.backgroundHeight)
        assertTrue(compact.avatarTop < compact.infoCardTop)
        assertTrue(compact.avatarBottom > compact.infoCardTop)
        assertTrue(compact.avatarTop < compact.backgroundHeight)
        assertEquals(compact.avatarTop + compact.avatarSize, compact.avatarBottom)
    }

    @Test
    fun overlapIsDrivenByTheCombinedCardAndAvatarRelationship() {
        val geometry = artistHeroGeometry(360.dp)

        assertEquals(72.dp, geometry.infoCardOverlap)
        assertEquals(188.dp, geometry.infoCardTop)
        assertEquals(58f, geometry.avatarProtrusionAboveCard.value, 0.001f)
        assertEquals(42f, geometry.avatarDepthInsideCard.value, 0.001f)
        assertEquals(54f, geometry.infoCardContentTopPadding.value, 0.001f)
        assertTrue(geometry.infoCardOverlap > geometry.avatarSize * 0.5f)
        assertTrue(geometry.avatarDepthInsideCard > geometry.avatarSize * 0.2f)
    }

    @Test
    fun biographyIsANarrowerCenteredBlockInsideCardContent() {
        val availableWidth = 360.dp
        val geometry = artistHeroGeometry(availableWidth)

        assertEquals(336.dp, geometry.infoCardWidth(availableWidth))
        assertEquals(304.dp, geometry.infoCardContentWidth(availableWidth))
        assertEquals(288.dp, geometry.biographyWidth(availableWidth))
        assertTrue(
            geometry.biographyWidth(availableWidth) <
                geometry.infoCardContentWidth(availableWidth)
        )
    }

    @Test
    fun heroMeasuredHeightUsesTheRealOverlappedCardBottom() {
        val geometry = artistHeroGeometry(360.dp)
        val infoCardHeight = 220.dp

        assertEquals(408.dp, geometry.measuredHeight(infoCardHeight))
        assertEquals(
            geometry.infoCardTop + infoCardHeight,
            geometry.measuredHeight(infoCardHeight)
        )
        assertTrue(
            geometry.measuredHeight(infoCardHeight) <
                geometry.backgroundHeight + infoCardHeight
        )
    }

    @Test
    fun artistPreviewsKeepSourceOrderAndApplyOnlyTheirLimits() {
        val songs = (0 until 14).toList()
        val albums = (0 until 9).toList()

        assertEquals(songs.take(10), artistSongPreview(songs))
        assertEquals(albums.take(6), artistAlbumPreview(albums))
        assertEquals((0 until 6).toList(), artistSongPreview((0 until 6).toList()))
        assertEquals((0 until 4).toList(), artistAlbumPreview((0 until 4).toList()))
        assertEquals((0 until 14).toList(), songs)
    }

    @Test
    fun previewMoreActionsCoverExactLimitUnderLimitOverLimitHasMoreAndProtocolError() {
        // 刚好等于预览上限且无下一页：不显示更多
        assertFalse(artistSongPreviewHasHeaderAction(songCount = 10, hasMorePages = false))
        assertFalse(artistAlbumPreviewHasTrailingAction(albumCount = 6, hasMorePages = false))
        assertFalse(artistPlaylistPreviewHasTrailingAction(playlistCount = 6, hasMorePages = false))

        // 刚好等于预览上限但有下一页：显示更多
        assertTrue(artistSongPreviewHasHeaderAction(songCount = 10, hasMorePages = true))
        assertTrue(artistAlbumPreviewHasTrailingAction(albumCount = 6, hasMorePages = true))
        assertTrue(artistPlaylistPreviewHasTrailingAction(playlistCount = 6, hasMorePages = true))

        // 少于预览上限但有下一页（包括过滤后 0 条）：显示更多
        assertTrue(artistSongPreviewHasHeaderAction(songCount = 3, hasMorePages = true))
        assertTrue(artistSongPreviewHasHeaderAction(songCount = 0, hasMorePages = true))
        assertTrue(artistAlbumPreviewHasTrailingAction(albumCount = 2, hasMorePages = true))
        assertTrue(artistPlaylistPreviewHasTrailingAction(playlistCount = 0, hasMorePages = true))

        // 已加载数量超过预览上限（例如首页 20 首歌曲 / 12 张专辑 / 12 个歌单）且无下一页：显示更多
        assertTrue(artistSongPreviewHasHeaderAction(songCount = 20, hasMorePages = false))
        assertTrue(artistAlbumPreviewHasTrailingAction(albumCount = 12, hasMorePages = false))
        assertTrue(artistPlaylistPreviewHasTrailingAction(playlistCount = 12, hasMorePages = false))

        // 发生协议游标异常（hasProtocolError = true）即使已加载数 <= 预览上限：也显示更多以便查看异常提示
        assertTrue(
            artistSongPreviewHasHeaderAction(
                songCount = 4,
                hasMorePages = false,
                hasProtocolError = true
            )
        )
        assertTrue(
            artistAlbumPreviewHasTrailingAction(
                albumCount = 6,
                hasMorePages = false,
                hasProtocolError = true
            )
        )
        assertTrue(
            artistPlaylistPreviewHasTrailingAction(
                playlistCount = 0,
                hasMorePages = false,
                hasProtocolError = true
            )
        )
        assertEquals((0 until 6).toList(), artistPlaylistPreview((0 until 9).toList()))
    }

    @Test
    fun artistSongsSectionTitleUsesProviderDescriptionOrSongFallback() {
        assertEquals("时间排序", artistSongsSectionTitle("  时间排序  "))
        assertEquals("歌曲", artistSongsSectionTitle(null))
        assertEquals("歌曲", artistSongsSectionTitle("   "))
    }

    @Test
    fun infoCardTintKeepsTheBaseSurfaceAsTheDominantLayer() {
        assertEquals(0.07f, ArtistInfoCardTintTopAlpha, 0f)
        assertEquals(0.01f, ArtistInfoCardTintBottomAlpha, 0f)
        assertTrue(ArtistInfoCardTintTopAlpha < 0.1f)
        assertTrue(ArtistInfoCardTintBottomAlpha < ArtistInfoCardTintTopAlpha)
    }

    @Test
    fun artistTintPrefersBannerAndNoBannerUsesTheSameArtistFallbackChain() {
        assertEquals(
            "banner",
            artistTintArtworkData(
                banner = "banner",
                avatar = "avatar",
                localArtwork = "local",
                providerArtwork = "provider"
            )
        )
        assertEquals(
            "avatar",
            artistTintArtworkData(
                banner = null,
                avatar = "avatar",
                localArtwork = "local",
                providerArtwork = "provider"
            )
        )
        assertNull(
            artistTintArtworkData(
                banner = null,
                avatar = null,
                localArtwork = null,
                providerArtwork = null
            )
        )
    }

    @Test
    fun bannerAndCloudUseTheSameStaticHeroGeometry() {
        val bannerGeometry = artistHeroGeometry(400.dp)
        val cloudGeometry = artistHeroGeometry(400.dp)

        assertEquals(bannerGeometry, cloudGeometry)
    }

    @Test
    fun socialStatsAreNullableAndNeverFabricated() {
        assertNull(artistSocialStatsText(ArtistSocialStats()))
        assertEquals(
            "12.4万 粉丝",
            artistSocialStatsText(ArtistSocialStats(followers = "12.4万"))
        )
        assertEquals(
            "12.4万 粉丝 · 38 关注",
            artistSocialStatsText(
                ArtistSocialStats(followers = "12.4万", following = "38")
            )
        )
    }

    @Test
    fun biographyPreviewUsesTwoLines() {
        assertEquals(2, ArtistBiographyPreviewMaxLines)
    }

    @Test
    fun shortBiographyDoesNotShowExpand() {
        assertFalse(
            artistBiographyExpandVisible(
                "Short biography",
                previewHasVisualOverflow = false
            )
        )
    }

    @Test
    fun longBiographyShowsExpand() {
        assertTrue(
            artistBiographyExpandVisible(
                "A biography longer than its two-line preview",
                previewHasVisualOverflow = true
            )
        )
    }

    @Test
    fun missingBiographyDoesNotReserveExpandSpace() {
        assertFalse(artistBiographyExpandVisible(null, previewHasVisualOverflow = true))
        assertFalse(artistBiographyExpandVisible("  ", previewHasVisualOverflow = true))
    }

    @Test
    fun biographyUsesTheInfoCardsCanonicalEnterOrder() {
        assertEquals(ArtistHeroElement.CardSurface.order, ArtistInfoCardEnterOrder)
    }

    @Test
    fun avatarOutlineDoesNotChangeTheMeasuredAvatarSize() {
        val presentation = artistAvatarPresentation(100.dp)

        assertEquals(100.dp, presentation.measuredSize)
        assertEquals(1.5.dp, presentation.outlineWidth)
    }

    @Test
    fun incomingBannerUsesCanonicalPageElementStart() {
        val progress = PageMotion.elementProgress(
            pageProgress = 0f,
            order = ArtistHeroElement.Background.order,
            orderCount = ArtistHeroElement.entries.size
        )
        val presentation = pageElementVisualState(
            PageTransitionPhase.Incoming,
            progress,
            signedOffsetYPx = 24f
        )

        assertEquals(0f, presentation.alpha, 0f)
        assertTrue(presentation.translationY > 0f)
    }

    @Test
    fun outgoingBannerUsesCanonicalDownwardFade() {
        val start = pageElementVisualState(PageTransitionPhase.Outgoing, 0f, 24f)
        val end = pageElementVisualState(PageTransitionPhase.Outgoing, 1f, 24f)

        assertEquals(1f, start.alpha, 0f)
        assertEquals(0f, start.translationY, 0f)
        assertEquals(0f, end.alpha, 0f)
        assertTrue(end.translationY > 0f)
    }

    @Test
    fun bannerReverseAndRecompositionFollowOnlyPageMasterProgress() {
        val forward = pageElementVisualState(PageTransitionPhase.Outgoing, 0.62f, 24f)
        val reversed = pageElementVisualState(PageTransitionPhase.Outgoing, 0.41f, 24f)
        val recomposed = pageElementVisualState(PageTransitionPhase.Outgoing, 0.41f, 24f)

        assertTrue(reversed.alpha > forward.alpha)
        assertEquals(reversed, recomposed)
    }

    @Test
    fun artistCloudIsPresentWithAndWithoutBanner() {
        assertTrue(artistCloudVisible(ArtistHeroBackgroundKind.Banner))
        assertTrue(artistCloudVisible(ArtistHeroBackgroundKind.Cloud))
    }

    @Test
    fun artworkReadinessTargetsStayStableUntilTheResourceBecomesReady() {
        assertEquals(0f, artistArtworkReadinessAlphaTarget(ready = false), 0f)
        assertEquals(1f, artistArtworkReadinessAlphaTarget(ready = true), 0f)
        assertEquals(1f, artistArtworkReadinessAlphaTarget(ready = true), 0f)
    }

    @Test
    fun bannerAndCloudReadinessUseIndependentTargets() {
        assertEquals(0f, artistArtworkReadinessAlphaTarget(ready = false), 0f)
        assertEquals(1f, artistArtworkReadinessAlphaTarget(ready = true), 0f)
    }

    @Test
    fun heroStateIsIsolatedAndRetainedByNavigationEntry() {
        val store = ArtistHeroStateStore()
        val first = store.ownerFor(
            entryKey = "artist-1",
            initialAvatar = null,
            initialBackgroundKind = ArtistHeroBackgroundKind.Banner
        )
        val second = store.ownerFor(
            entryKey = "artist-2",
            initialAvatar = null,
            initialBackgroundKind = ArtistHeroBackgroundKind.Cloud
        )

        first.updatePresentation(
            avatar = null,
            backgroundKind = ArtistHeroBackgroundKind.Banner,
            cloudColor = Color.Red
        )
        first.focusRequested = true
        assertTrue(first.focusRequested)
        assertFalse(second.focusRequested)
        assertEquals(Color.Red, store.owner("artist-1")?.resolvedCloudColor)
        assertEquals(first, store.owner("artist-1"))

        store.retainEntries(setOf("artist-2"))
        assertNull(store.owner("artist-1"))
        assertEquals(second, store.owner("artist-2"))
    }

    @Test
    fun loadingUsesSevenStableSkeletonRowsWithSeparateRealContentIdentity() {
        assertEquals(7, artistLoadingSkeletonKeys().size)
        assertEquals(7, artistLoadingSkeletonKeys().distinct().size)
        assertFalse(
            artistLoadingContentIdentity("entry") == artistRealContentIdentity("entry")
        )
    }

    @Test
    fun providerReadyEmptyEndsLoadingWithoutCreatingSongSlot() {
        assertEquals(
            ArtistPrimaryContentPresentation.Loading,
            artistPrimaryContentPresentation(
                hasLocalContent = false,
                providerSongsLoaded = false,
                hasSongs = false
            )
        )
        assertEquals(
            ArtistPrimaryContentPresentation.Empty,
            artistPrimaryContentPresentation(
                hasLocalContent = false,
                providerSongsLoaded = true,
                hasSongs = false
            )
        )
    }

    @Test
    fun artistScrollOwnerSurvivesChildAndNewEntryStartsAtTop() {
        val store = ArtistScrollStateStore()
        val first = store.ownerFor("artist-1")
        first.update(firstVisibleItemIndex = 4, firstVisibleItemScrollOffset = 28)

        assertEquals(ArtistScrollPosition(4, 28), store.ownerFor("artist-1").position)
        assertEquals(ArtistScrollPosition(), store.ownerFor("artist-2").position)
    }

    @Test
    fun artistScrollOwnerRetainsOneOverviewPosition() {
        val owner = ArtistScrollStateOwner("artist")
        owner.update(
            firstVisibleItemIndex = 8,
            firstVisibleItemScrollOffset = 12
        )

        assertEquals(ArtistScrollPosition(8, 12), owner.position)
    }

    @Test
    fun artistScrollOwnerRetainsAlbumsPreviewPositionPerEntry() {
        val store = ArtistScrollStateStore()
        val artistA = store.ownerFor("artist-a")
        val artistB = store.ownerFor("artist-b")
        val repeatedArtistA = store.ownerFor("artist-a-second-entry")

        artistA.updateAlbumsPreview(4, 19)
        artistA.updatePlaylistsPreview(2, 31)

        assertEquals(ArtistScrollPosition(4, 19), artistA.albumsPreviewPosition)
        assertEquals(ArtistScrollPosition(2, 31), artistA.playlistsPreviewPosition)
        assertEquals(ArtistScrollPosition(), artistB.albumsPreviewPosition)
        assertEquals(ArtistScrollPosition(), artistB.playlistsPreviewPosition)
        assertEquals(ArtistScrollPosition(), repeatedArtistA.albumsPreviewPosition)
        assertEquals(ArtistScrollPosition(), repeatedArtistA.playlistsPreviewPosition)
        assertEquals(artistA, store.ownerFor("artist-a"))
    }

    @Test
    fun topBarReadabilityUsesSharedProgressOnlyForTheCurrentOwner() {
        val presentation = artistTopBarVisualPresentation(0.4f)

        assertEquals(0.4f, presentation.foregroundAlpha, 0f)
        assertEquals(-0.6f, presentation.foregroundTranslationYFraction, 0.0001f)
        assertEquals(0.4f, artistTopBarContentOcclusionProgress(0.4f, true), 0f)
        assertEquals(0f, artistTopBarContentOcclusionProgress(1f, false), 0f)
    }

    @Test
    fun topBarThresholdsUseMeasuredHeroHeightAndHysteresis() {
        val thresholds = artistTopBarThresholds(
            heroHeightPx = 520,
            topBarHeightPx = 80,
            hysteresisPx = 24
        )

        assertEquals(440, thresholds.showPx)
        assertEquals(416, thresholds.hidePx)
        assertFalse(artistTopBarVisible(false, 0, 439, thresholds))
        assertTrue(artistTopBarVisible(false, 0, 440, thresholds))
        assertTrue(artistTopBarVisible(true, 0, 430, thresholds))
        assertFalse(artistTopBarVisible(true, 0, 416, thresholds))
    }

    @Test
    fun onlineArtistSectionPresentationsDistinguishAllPaginatedStatesAndHideTrulyEmptyOnly() {
        // 1. Not initialized -> Loading
        assertEquals(
            ArtistSectionPresentation.Loading,
            artistSongsSectionPresentation(hasLocalContent = false, hasSongs = false, pageState = null)
        )
        assertEquals(
            ArtistSectionPresentation.Loading,
            artistAlbumsSectionPresentation(hasLocalContent = false, hasAlbums = false, pageState = null)
        )
        assertEquals(
            ArtistSectionPresentation.Loading,
            artistPlaylistsSectionPresentation(hasLocalContent = false, hasPlaylists = false, pageState = null)
        )

        // 2. Initial Loading, or empty page 1 while auto-following next page -> Loading (overview visible)
        val initialLoading = ProviderPaginatedCollectionState<String>(
            initialLoadState = ProviderCatalogLoadState.Loading
        )
        val autoFollowLoading = ProviderPaginatedCollectionState<String>(
            items = emptyList(),
            nextCursor = "c1",
            initialLoadState = ProviderCatalogLoadState.Loaded,
            appendState = ProviderPaginationAppendState.Loading
        )
        assertEquals(
            ArtistSectionPresentation.Loading,
            artistSongsSectionPresentation(hasLocalContent = false, hasSongs = false, pageState = initialLoading)
        )
        assertEquals(
            ArtistSectionPresentation.Loading,
            artistSongsSectionPresentation(hasLocalContent = false, hasSongs = false, pageState = autoFollowLoading)
        )

        // 3. Loaded with items (including progressive preview top-up appendState = Loading, or Failed / Terminated)
        //    -> Ready (overview visible immediately, never resets back to skeleton Loading!)
        for (state in listOf(
            ProviderPaginatedCollectionState(
                items = listOf("a"),
                nextCursor = "c1",
                initialLoadState = ProviderCatalogLoadState.Loaded,
                appendState = ProviderPaginationAppendState.Loading
            ),
            ProviderPaginatedCollectionState(
                items = listOf("a"),
                nextCursor = "c1",
                initialLoadState = ProviderCatalogLoadState.Loaded,
                appendState = ProviderPaginationAppendState.Idle
            ),
            ProviderPaginatedCollectionState(
                items = listOf("a"),
                nextCursor = "c1",
                initialLoadState = ProviderCatalogLoadState.Loaded,
                appendState = ProviderPaginationAppendState.Failed
            ),
            ProviderPaginatedCollectionState(
                items = listOf("a"),
                nextCursor = null,
                initialLoadState = ProviderCatalogLoadState.Loaded,
                appendState = ProviderPaginationAppendState.TerminatedByInvalidCursor
            )
        )) {
            assertEquals(
                ArtistSectionPresentation.Ready,
                artistSongsSectionPresentation(hasLocalContent = false, hasSongs = true, pageState = state)
            )
            assertEquals(
                ArtistSectionPresentation.Ready,
                artistAlbumsSectionPresentation(hasLocalContent = false, hasAlbums = true, pageState = state)
            )
            assertEquals(
                ArtistSectionPresentation.Ready,
                artistPlaylistsSectionPresentation(hasLocalContent = false, hasPlaylists = true, pageState = state)
            )
        }

        // 4. Truly empty (isEndReached && items.isEmpty()) -> Empty, hidden on online Artist overview
        val trulyEmptyState = ProviderPaginatedCollectionState<String>(
            items = emptyList(),
            nextCursor = null,
            initialLoadState = ProviderCatalogLoadState.Loaded,
            appendState = ProviderPaginationAppendState.Idle
        )
        assertTrue(trulyEmptyState.isTrulyEmpty)
        val emptySongs = artistSongsSectionPresentation(
            hasLocalContent = false,
            hasSongs = false,
            pageState = trulyEmptyState
        )
        val emptyAlbums = artistAlbumsSectionPresentation(
            hasLocalContent = false,
            hasAlbums = false,
            pageState = trulyEmptyState
        )
        val emptyPlaylists = artistPlaylistsSectionPresentation(
            hasLocalContent = false,
            hasPlaylists = false,
            pageState = trulyEmptyState
        )
        assertEquals(ArtistSectionPresentation.Empty, emptySongs)
        assertEquals(ArtistSectionPresentation.Empty, emptyAlbums)
        assertEquals(ArtistSectionPresentation.Empty, emptyPlaylists)

        val allEmptyOnlineVisibility = artistPageContentVisibility(
            songsPresentation = emptySongs,
            albumsPresentation = emptyAlbums,
            playlistsPresentation = emptyPlaylists,
            hasStatistics = false,
            hasLocalContent = false
        )
        assertFalse(allEmptyOnlineVisibility.showSongs)
        assertFalse(allEmptyOnlineVisibility.showAlbums)
        assertFalse(allEmptyOnlineVisibility.showPlaylists)

        // 5. Empty items WITH hasMore == true (PausedAfterEmptyPages or filtered Idle) -> ContinuationPaused,
        //    MUST NOT hide overview section!
        for (emptyHasMoreState in listOf(
            ProviderPaginatedCollectionState<String>(
                items = emptyList(),
                nextCursor = "c4",
                initialLoadState = ProviderCatalogLoadState.Loaded,
                appendState = ProviderPaginationAppendState.PausedAfterEmptyPages
            ),
            ProviderPaginatedCollectionState<String>(
                items = emptyList(),
                nextCursor = "c2",
                initialLoadState = ProviderCatalogLoadState.Loaded,
                appendState = ProviderPaginationAppendState.Idle
            )
        )) {
            val pausedSongs = artistSongsSectionPresentation(
                hasLocalContent = false,
                hasSongs = false,
                pageState = emptyHasMoreState
            )
            val pausedAlbums = artistAlbumsSectionPresentation(
                hasLocalContent = false,
                hasAlbums = false,
                pageState = emptyHasMoreState
            )
            val pausedPlaylists = artistPlaylistsSectionPresentation(
                hasLocalContent = false,
                hasPlaylists = false,
                pageState = emptyHasMoreState
            )
            assertEquals(ArtistSectionPresentation.ContinuationPaused, pausedSongs)
            assertEquals(ArtistSectionPresentation.ContinuationPaused, pausedAlbums)
            assertEquals(ArtistSectionPresentation.ContinuationPaused, pausedPlaylists)
            val pausedVisibility = artistPageContentVisibility(
                songsPresentation = pausedSongs,
                albumsPresentation = pausedAlbums,
                playlistsPresentation = pausedPlaylists,
                hasStatistics = false,
                hasLocalContent = false
            )
            assertTrue(pausedVisibility.showSongs)
            assertTrue(pausedVisibility.showAlbums)
            assertTrue(pausedVisibility.showPlaylists)
        }

        // 6. Empty items WITH TerminatedByInvalidCursor -> ProtocolError, MUST NOT hide overview section!
        val emptyProtocolErrorState = ProviderPaginatedCollectionState<String>(
            items = emptyList(),
            nextCursor = null,
            initialLoadState = ProviderCatalogLoadState.Loaded,
            appendState = ProviderPaginationAppendState.TerminatedByInvalidCursor
        )
        val protocolErrorSongs = artistSongsSectionPresentation(
            hasLocalContent = false,
            hasSongs = false,
            pageState = emptyProtocolErrorState
        )
        assertEquals(ArtistSectionPresentation.ProtocolError, protocolErrorSongs)
        assertTrue(artistOverviewSectionVisible(protocolErrorSongs, hasLocalContent = false))

        // 7. Initial load failed or empty append failed -> Error (overview keeps section visible to retry)
        for (failedState in listOf(
            ProviderPaginatedCollectionState<String>(
                initialLoadState = ProviderCatalogLoadState.Failed
            ),
            ProviderPaginatedCollectionState<String>(
                items = emptyList(),
                nextCursor = "c1",
                initialLoadState = ProviderCatalogLoadState.Loaded,
                appendState = ProviderPaginationAppendState.Failed
            )
        )) {
            assertEquals(
                ArtistSectionPresentation.Error,
                artistSongsSectionPresentation(hasLocalContent = false, hasSongs = false, pageState = failedState)
            )
            assertEquals(
                ArtistSectionPresentation.Error,
                artistAlbumsSectionPresentation(hasLocalContent = false, hasAlbums = false, pageState = failedState)
            )
            assertEquals(
                ArtistSectionPresentation.Error,
                artistPlaylistsSectionPresentation(hasLocalContent = false, hasPlaylists = false, pageState = failedState)
            )
        }

        // 8. Capability unsupported (Unavailable) -> Hidden (no infinite skeleton)
        val unavailableState = ProviderPaginatedCollectionState<String>(
            initialLoadState = ProviderCatalogLoadState.Unavailable
        )
        val unsupportedSongs = artistSongsSectionPresentation(
            hasLocalContent = false,
            hasSongs = false,
            pageState = unavailableState
        )
        val unsupportedAlbums = artistAlbumsSectionPresentation(
            hasLocalContent = false,
            hasAlbums = false,
            pageState = unavailableState
        )
        val unsupportedPlaylists = artistPlaylistsSectionPresentation(
            hasLocalContent = false,
            hasPlaylists = false,
            pageState = unavailableState
        )
        assertEquals(ArtistSectionPresentation.Hidden, unsupportedSongs)
        assertEquals(ArtistSectionPresentation.Hidden, unsupportedAlbums)
        assertEquals(ArtistSectionPresentation.Hidden, unsupportedPlaylists)
        val visibility = artistPageContentVisibility(
            songsPresentation = unsupportedSongs,
            albumsPresentation = unsupportedAlbums,
            playlistsPresentation = unsupportedPlaylists,
            hasStatistics = false,
            hasLocalContent = false
        )
        assertFalse(visibility.showSongs)
        assertFalse(visibility.showAlbums)
        assertFalse(visibility.showPlaylists)
    }

    @Test
    fun sectionErrorStatesStayVisibleIndependentlyAndLocalArtistPageStaysUnchanged() {
        val songFailedVisibility = artistPageContentVisibility(
            songsPresentation = ArtistSectionPresentation.Error,
            albumsPresentation = ArtistSectionPresentation.Empty,
            playlistsPresentation = ArtistSectionPresentation.Ready,
            hasStatistics = true,
            hasLocalContent = false
        )
        assertTrue(songFailedVisibility.showSongs)
        assertFalse(songFailedVisibility.showAlbums)
        assertTrue(songFailedVisibility.showPlaylists)

        val playlistFailedVisibility = artistPageContentVisibility(
            songsPresentation = ArtistSectionPresentation.Empty,
            albumsPresentation = ArtistSectionPresentation.Empty,
            playlistsPresentation = ArtistSectionPresentation.Error,
            hasStatistics = false,
            hasLocalContent = false
        )
        assertFalse(playlistFailedVisibility.showSongs)
        assertFalse(playlistFailedVisibility.showAlbums)
        assertTrue(playlistFailedVisibility.showPlaylists)

        // Local artist page ignores online ProviderPaginatedCollectionState completely
        for (onlineState in listOf(
            null,
            ProviderPaginatedCollectionState<String>(initialLoadState = ProviderCatalogLoadState.Loading),
            ProviderPaginatedCollectionState<String>(initialLoadState = ProviderCatalogLoadState.Failed),
            ProviderPaginatedCollectionState<String>(initialLoadState = ProviderCatalogLoadState.Unavailable),
            ProviderPaginatedCollectionState<String>(
                items = emptyList(),
                nextCursor = "c1",
                initialLoadState = ProviderCatalogLoadState.Loaded,
                appendState = ProviderPaginationAppendState.PausedAfterEmptyPages
            ),
            ProviderPaginatedCollectionState<String>(
                items = emptyList(),
                nextCursor = null,
                initialLoadState = ProviderCatalogLoadState.Loaded,
                appendState = ProviderPaginationAppendState.TerminatedByInvalidCursor
            )
        )) {
            val localEmptySongs = artistSongsSectionPresentation(hasLocalContent = true, hasSongs = false, pageState = onlineState)
            val localEmptyAlbums = artistAlbumsSectionPresentation(hasLocalContent = true, hasAlbums = false, pageState = onlineState)
            val localPlaylists = artistPlaylistsSectionPresentation(hasLocalContent = true, hasPlaylists = true, pageState = onlineState)
            assertEquals(
                ArtistSectionPresentation.Ready,
                artistSongsSectionPresentation(hasLocalContent = true, hasSongs = true, pageState = onlineState)
            )
            assertEquals(ArtistSectionPresentation.Empty, localEmptySongs)
            assertEquals(
                ArtistSectionPresentation.Ready,
                artistAlbumsSectionPresentation(hasLocalContent = true, hasAlbums = true, pageState = onlineState)
            )
            assertEquals(ArtistSectionPresentation.Hidden, localEmptyAlbums)
            assertEquals(ArtistSectionPresentation.Hidden, localPlaylists)

            val localEmptyVisibility = artistPageContentVisibility(
                songsPresentation = localEmptySongs,
                albumsPresentation = localEmptyAlbums,
                playlistsPresentation = localPlaylists,
                hasStatistics = true,
                hasLocalContent = true
            )
            assertTrue(localEmptyVisibility.showSongs)
            assertFalse(localEmptyVisibility.showAlbums)
            assertFalse(localEmptyVisibility.showPlaylists)
        }
    }

    @Test
    fun paginationFooterModelMapsAppendStatesWithoutShowingNormalEndFooter() {
        // Normal end (Idle, nextCursor = null) -> null (no "没有更多了")
        assertNull(
            artistPaginationFooterModel(
                ProviderPaginatedCollectionState(
                    items = listOf("song-1"),
                    nextCursor = null,
                    initialLoadState = ProviderCatalogLoadState.Loaded,
                    appendState = ProviderPaginationAppendState.Idle
                )
            )
        )
        // Idle with more pages -> null (waiting for scroll trigger)
        assertNull(
            artistPaginationFooterModel(
                ProviderPaginatedCollectionState(
                    items = listOf("song-1"),
                    nextCursor = "c2",
                    initialLoadState = ProviderCatalogLoadState.Loaded,
                    appendState = ProviderPaginationAppendState.Idle
                )
            )
        )
        // Loading -> Loading spinner
        assertEquals(
            ArtistPaginationFooterModel.Loading,
            artistPaginationFooterModel(
                ProviderPaginatedCollectionState(
                    items = listOf("song-1"),
                    nextCursor = "c2",
                    initialLoadState = ProviderCatalogLoadState.Loaded,
                    appendState = ProviderPaginationAppendState.Loading
                )
            )
        )
        // Failed -> RetryFailed
        assertEquals(
            ArtistPaginationFooterModel.RetryFailed("加载失败，重试"),
            artistPaginationFooterModel(
                ProviderPaginatedCollectionState(
                    items = listOf("song-1"),
                    nextCursor = "c2",
                    initialLoadState = ProviderCatalogLoadState.Loaded,
                    appendState = ProviderPaginationAppendState.Failed
                )
            )
        )
        // PausedAfterEmptyPages -> ContinueAfterEmptyPages
        assertEquals(
            ArtistPaginationFooterModel.ContinueAfterEmptyPages("前序分页暂无可展示内容，继续加载"),
            artistPaginationFooterModel(
                ProviderPaginatedCollectionState(
                    items = listOf("song-1"),
                    nextCursor = "c4",
                    initialLoadState = ProviderCatalogLoadState.Loaded,
                    appendState = ProviderPaginationAppendState.PausedAfterEmptyPages
                )
            )
        )
        // TerminatedByInvalidCursor -> static InvalidCursorNotice (no retry button)
        assertEquals(
            ArtistPaginationFooterModel.InvalidCursorNotice("分页游标异常，已停止继续加载"),
            artistPaginationFooterModel(
                ProviderPaginatedCollectionState(
                    items = listOf("song-1"),
                    nextCursor = null,
                    initialLoadState = ProviderCatalogLoadState.Loaded,
                    appendState = ProviderPaginationAppendState.TerminatedByInvalidCursor
                )
            )
        )
    }

    @Test
    fun entityPaginationThresholdExcludesHeaderAndFooterFromEntityCount() {
        // Songs LazyColumn: headerItemCount = 1, entityCount = 20 (lazy indices 1..20), prefetch = 5
        // Last visible entity index = 13 (lazyIndex = 14) -> remaining = 20 - 1 - 13 = 6 -> false
        assertFalse(
            shouldTriggerEntityPaginationLoadMore(
                visibleItemIndices = listOf(0, 1, 10, 14),
                headerItemCount = 1,
                entityCount = 20,
                prefetchRemainingCount = 5
            )
        )
        // Last visible entity index = 14 (lazyIndex = 15) -> remaining = 20 - 1 - 14 = 5 -> true
        assertTrue(
            shouldTriggerEntityPaginationLoadMore(
                visibleItemIndices = listOf(10, 15),
                headerItemCount = 1,
                entityCount = 20,
                prefetchRemainingCount = 5
            )
        )
        // Header alone visible -> false even when entityCount <= prefetch
        assertFalse(
            shouldTriggerEntityPaginationLoadMore(
                visibleItemIndices = listOf(0),
                headerItemCount = 1,
                entityCount = 3,
                prefetchRemainingCount = 5
            )
        )
        // Trailing Footer appearing/disappearing (lazyIndex = 21 when header = 1, entityCount = 20)
        // clamps to entityCount - 1 and never inflates entityCount!
        assertFalse(
            shouldTriggerEntityPaginationLoadMore(
                visibleItemIndices = listOf(5, 14),
                headerItemCount = 1,
                entityCount = 20,
                prefetchRemainingCount = 5
            )
        )
        assertTrue(
            shouldTriggerEntityPaginationLoadMore(
                visibleItemIndices = listOf(15, 20, 21),
                headerItemCount = 1,
                entityCount = 20,
                prefetchRemainingCount = 5
            )
        )

        // Albums / Playlists LazyVerticalGrid: headerItemCount = 0, entityCount = 12 (indices 0..11), prefetch = 6
        // Last visible index = 4 -> remaining = 12 - 1 - 4 = 7 -> false
        assertFalse(
            shouldTriggerEntityPaginationLoadMore(
                visibleItemIndices = listOf(0, 1, 2, 3, 4),
                headerItemCount = 0,
                entityCount = 12,
                prefetchRemainingCount = 6
            )
        )
        // Last visible index = 5 -> remaining = 12 - 1 - 5 = 6 -> true
        assertTrue(
            shouldTriggerEntityPaginationLoadMore(
                visibleItemIndices = listOf(0, 1, 2, 3, 4, 5),
                headerItemCount = 0,
                entityCount = 12,
                prefetchRemainingCount = 6
            )
        )
    }

    @Test
    fun autoLoadMoreGateRequiresActiveCurrentOnlinePageAndCanAutoLoadMore() {
        val readyAutoState = ProviderPaginatedCollectionState(
            items = listOf("s1"),
            nextCursor = "c2",
            initialLoadState = ProviderCatalogLoadState.Loaded,
            appendState = ProviderPaginationAppendState.Idle
        )
        assertTrue(
            canAutoRequestArtistCollectionMore(
                hasLocalContent = false,
                isPageActive = true,
                transitionPhase = PageTransitionPhase.Current,
                pageState = readyAutoState,
                nearBottom = true
            )
        )
        assertFalse(
            canAutoRequestArtistCollectionMore(
                hasLocalContent = false,
                isPageActive = true,
                transitionPhase = PageTransitionPhase.Current,
                pageState = readyAutoState,
                nearBottom = false
            )
        )
        // Local artist page never auto-loads online pages
        assertFalse(
            canAutoRequestArtistCollectionMore(
                hasLocalContent = true,
                isPageActive = true,
                transitionPhase = PageTransitionPhase.Current,
                pageState = readyAutoState,
                nearBottom = true
            )
        )
        // Backstack / inactive page never auto-loads
        assertFalse(
            canAutoRequestArtistCollectionMore(
                hasLocalContent = false,
                isPageActive = false,
                transitionPhase = PageTransitionPhase.Current,
                pageState = readyAutoState,
                nearBottom = true
            )
        )
        // Incoming / Outgoing transition never auto-loads
        assertFalse(
            canAutoRequestArtistCollectionMore(
                hasLocalContent = false,
                isPageActive = true,
                transitionPhase = PageTransitionPhase.Incoming,
                pageState = readyAutoState,
                nearBottom = true
            )
        )
        assertFalse(
            canAutoRequestArtistCollectionMore(
                hasLocalContent = false,
                isPageActive = true,
                transitionPhase = PageTransitionPhase.Outgoing,
                pageState = readyAutoState,
                nearBottom = true
            )
        )
        // Non-Idle appendState (Loading / Failed / PausedAfterEmptyPages / TerminatedByInvalidCursor) never auto-loads
        for (blockedState in listOf(
            readyAutoState.copy(appendState = ProviderPaginationAppendState.Loading),
            readyAutoState.copy(appendState = ProviderPaginationAppendState.Failed),
            readyAutoState.copy(appendState = ProviderPaginationAppendState.PausedAfterEmptyPages),
            ProviderPaginatedCollectionState(
                items = listOf("s1"),
                nextCursor = null,
                initialLoadState = ProviderCatalogLoadState.Loaded,
                appendState = ProviderPaginationAppendState.TerminatedByInvalidCursor
            )
        )) {
            assertFalse(
                canAutoRequestArtistCollectionMore(
                    hasLocalContent = false,
                    isPageActive = true,
                    transitionPhase = PageTransitionPhase.Current,
                    pageState = blockedState,
                    nearBottom = true
                )
            )
        }
    }

    @Test
    fun artistDefaultPageSizesAndPreviewLimitsStayAlignedWithSpecification() {
        assertEquals(50, DefaultArtistSongsPageSize)
        assertEquals(30, DefaultArtistAlbumsPageSize)
        assertEquals(30, DefaultArtistPlaylistsPageSize)
        assertEquals(1, MinProviderCollectionPageSize)
        assertEquals(100, MaxProviderCollectionPageSize)

        assertEquals(10, DefaultArtistSongsPreviewCount)
        assertEquals(6, DefaultArtistAlbumsPreviewCount)
        assertEquals(6, DefaultArtistPlaylistsPreviewCount)
        assertEquals(DefaultArtistSongsPreviewCount, ArtistSongPreviewLimit)
        assertEquals(DefaultArtistAlbumsPreviewCount, ArtistAlbumPreviewLimit)
        assertEquals(DefaultArtistPlaylistsPreviewCount, ArtistPlaylistPreviewLimit)
    }

    @Test
    fun duplicateAlbumTrackSelectionKeysStayUniqueWhilePreservingTrackOrder() {
        val ids = listOf(
            ink.tenqui.flowtone.data.online.ProviderEntityIdentity("ext", "track-1"),
            ink.tenqui.flowtone.data.online.ProviderEntityIdentity("ext", "track-2"),
            ink.tenqui.flowtone.data.online.ProviderEntityIdentity("ext", "track-1")
        )
        val keys = providerPlaylistSelectionKeys(ids)
        assertEquals(3, keys.size)
        assertEquals(3, keys.distinct().size)
    }
}
