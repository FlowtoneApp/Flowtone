package ink.tenqui.flowtone.app

import ink.tenqui.flowtone.data.local.localArtistStableId
import ink.tenqui.flowtone.core.online.ArtistMetadata
import ink.tenqui.flowtone.core.online.ExtensionImage
import ink.tenqui.flowtone.data.online.ProviderAlbum
import ink.tenqui.flowtone.data.online.ProviderLikedSongs
import ink.tenqui.flowtone.data.online.ProviderArtist
import ink.tenqui.flowtone.data.online.ProviderPlaylistSearchItem
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodIdentity
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.permission.NetworkOriginPermission
import ink.tenqui.flowtone.data.online.ArtistSongOrderInfo
import ink.tenqui.flowtone.data.online.ProviderEntityIdentity
import ink.tenqui.flowtone.data.online.displayTitleOrNull
import ink.tenqui.flowtone.data.online.preferredProfileArtwork
import ink.tenqui.flowtone.data.online.sanitizedFor
import ink.tenqui.flowtone.data.search.GlobalSearchUiState
import ink.tenqui.flowtone.viewmodel.ActiveProviderAlbumDemand
import ink.tenqui.flowtone.viewmodel.ActiveProviderArtistDemand
import ink.tenqui.flowtone.viewmodel.ProviderArtistWorkRequirement

/** Artist destination identity remains source-scoped; local and Provider names are not merged. */
internal sealed interface ArtistDestinationIdentity {
    val displayName: String
    val stableId: String
    val avatar: ExtensionImage?
    val hasLocalContent: Boolean
    val profileMetadata: ArtistMetadata?
        get() = null
    val songOrder: ArtistSongOrderInfo?
        get() = null

    data class Local(
        val name: String
    ) : ArtistDestinationIdentity {
        override val displayName: String
            get() = name.trim()
        override val stableId: String
            get() = "local:${localArtistStableId(displayName)}"
        override val avatar: ExtensionImage? = null
        override val hasLocalContent: Boolean = true
    }

    data class Provider(
        val providerId: String,
        val artistId: String,
        override val displayName: String,
        override val avatar: ExtensionImage?,
        override val profileMetadata: ArtistMetadata? = null,
        override val songOrder: ArtistSongOrderInfo? = null
    ) : ArtistDestinationIdentity {
        override val stableId: String
            get() = "provider:${providerId.trim()}\u0000${artistId.trim()}"
        override val hasLocalContent: Boolean = false
    }
}

internal sealed interface AlbumDestinationIdentity {
    val stableId: String

    data class Local(val albumId: Long) : AlbumDestinationIdentity {
        override val stableId: String = "local:$albumId"
    }

    data class Provider(
        val providerId: String,
        val albumId: String
    ) : AlbumDestinationIdentity {
        override val stableId: String
            get() = "provider:${providerId.trim()}\u0000${albumId.trim()}"
    }
}

/**
 * 页面级 Secondary 导航的稳定 payload。页面离场时仍由该值提供 identity，
 * 不依赖会在当前导航改变后更新的选择状态。
 */
internal sealed interface SecondaryDestination {
    val page: SecondaryPage

    data class Standard(
        override val page: SecondaryPage
    ) : SecondaryDestination

    data class Playlist(
        val playlistId: String?,
        val title: String,
        val providerPlaylist: ProviderPlaylistSearchItem? = null
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.Playlist
    }

    data class ProviderLikedSongsDetail(val collection: ProviderLikedSongs) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.Playlist
    }

    class Album(
        val identity: AlbumDestinationIdentity,
        val title: String,
        val providerAlbum: ProviderAlbum? = null,
        val parentArtist: ArtistDestinationIdentity? = null
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.Album
        val stableId: String get() = identity.stableId

        constructor(
            albumId: Long,
            title: String,
            parentArtist: ArtistDestinationIdentity? = null
        ) : this(
            identity = AlbumDestinationIdentity.Local(albumId),
            title = title,
            parentArtist = parentArtist
        )

        constructor(
            album: ProviderAlbum,
            parentArtist: ArtistDestinationIdentity? = null
        ) : this(
            identity = AlbumDestinationIdentity.Provider(album.providerId, album.id),
            title = album.title,
            providerAlbum = album,
            parentArtist = parentArtist
        )

        override fun equals(other: Any?): Boolean = other is Album && stableId == other.stableId

        override fun hashCode(): Int = stableId.hashCode()

        override fun toString(): String = "Album(identity=$identity, title=$title)"
    }

    class Artist(
        val identity: ArtistDestinationIdentity
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.Artist
        val name: String
            get() = identity.displayName
        val stableId: String
            get() = identity.stableId

        constructor(name: String) : this(ArtistDestinationIdentity.Local(name))

        override fun equals(other: Any?): Boolean {
            return other is Artist && stableId == other.stableId
        }

        override fun hashCode(): Int = stableId.hashCode()

        override fun toString(): String = "Artist(identity=$identity)"
    }

    data class ArtistSongs(
        val parentArtist: ArtistDestinationIdentity
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.Artist
    }

    data class ArtistAlbums(
        val parentArtist: ArtistDestinationIdentity
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.Artist
    }

    data class ArtistPlaylists(
        val parentArtist: ArtistDestinationIdentity
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.Artist
    }

    data object ExtensionInstall : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.ExtensionInstall
    }

    data object CredentialSources : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.CredentialSources
    }

    class CredentialPlatformLogin(
        val realm: String,
        val fallbackPlatformName: String
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.CredentialPlatformLogin

        override fun equals(other: Any?): Boolean =
            other is CredentialPlatformLogin && realm == other.realm

        override fun hashCode(): Int = realm.hashCode()

        override fun toString(): String = "CredentialPlatformLogin(realm=$realm)"
    }

    class CredentialLoginExecution(
        val methodIdentity: ExtensionLoginMethodIdentity,
        val fallbackMethodTitle: String
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.CredentialLoginExecution

        override fun equals(other: Any?): Boolean =
            other is CredentialLoginExecution && methodIdentity == other.methodIdentity

        override fun hashCode(): Int = methodIdentity.hashCode()

        override fun toString(): String =
            "CredentialLoginExecution(extensionId=${methodIdentity.extensionId}, methodId=${methodIdentity.loginMethodId})"
    }

    data class CredentialAccountDetail(
        val sourceId: String
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.CredentialAccountDetail
    }

    data class CredentialSourceEdit(
        val sourceId: String?
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.CredentialSourceEdit
    }

    class ExtensionSettings(
        val installed: InstalledExtension
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.ExtensionSettings
        val extensionId: String get() = installed.manifest.id

        override fun equals(other: Any?): Boolean =
            other is ExtensionSettings && extensionId == other.extensionId

        override fun hashCode(): Int = extensionId.hashCode()
    }

    class ExtensionConfiguration(
        val installed: InstalledExtension
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.ExtensionConfiguration
        val extensionId: String get() = installed.manifest.id

        override fun equals(other: Any?): Boolean =
            other is ExtensionConfiguration && extensionId == other.extensionId

        override fun hashCode(): Int = extensionId.hashCode()
    }

    data class ExtensionNetworkAccess(
        val permissions: Set<NetworkOriginPermission>
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.ExtensionNetworkAccess
    }

    class ExtensionCredentialGrants(val installed: InstalledExtension) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.ExtensionCredentialGrants
        val extensionId: String get() = installed.manifest.id
        override fun equals(other: Any?): Boolean =
            other is ExtensionCredentialGrants && extensionId == other.extensionId
        override fun hashCode(): Int = extensionId.hashCode()
    }

    class ExtensionCredentialSourcePicker(
        val installed: InstalledExtension,
        val requestId: String
    ) : SecondaryDestination {
        override val page: SecondaryPage = SecondaryPage.ExtensionCredentialSourcePicker
        val extensionId: String get() = installed.manifest.id
        override fun equals(other: Any?): Boolean = other is ExtensionCredentialSourcePicker &&
            extensionId == other.extensionId && requestId == other.requestId
        override fun hashCode(): Int = 31 * extensionId.hashCode() + requestId.hashCode()
    }
}

internal enum class SecondaryTopPresentationOwner { ArtistTopBar, StandardTopBar }

internal fun secondaryTopPresentationOwner(
    destination: SecondaryDestination?
): SecondaryTopPresentationOwner = when (destination) {
    is SecondaryDestination.Artist,
    is SecondaryDestination.ArtistSongs,
    is SecondaryDestination.ArtistAlbums,
    is SecondaryDestination.ArtistPlaylists -> SecondaryTopPresentationOwner.ArtistTopBar
    is SecondaryDestination.Album -> if (destination.parentArtist != null) {
        SecondaryTopPresentationOwner.ArtistTopBar
    } else {
        SecondaryTopPresentationOwner.StandardTopBar
    }
    else -> SecondaryTopPresentationOwner.StandardTopBar
}

internal data class SecondaryStackEntry(
    val id: Long,
    val destination: SecondaryDestination
)

internal data class ArtistTopBarRoute(
    val artistEntryKey: String,
    val artist: SecondaryDestination.Artist,
    val pathEntryKey: String? = null,
    val pathSegments: List<String> = emptyList()
)

internal fun artistTopBarIdentityVisible(
    route: ArtistTopBarRoute,
    scrollIdentityVisible: Boolean
): Boolean = route.pathSegments.isNotEmpty() || scrollIdentityVisible

internal fun artistTopBarRoute(entries: List<SecondaryStackEntry>): ArtistTopBarRoute? {
    val currentEntry = entries.lastOrNull() ?: return null
    return when (val current = currentEntry.destination) {
        is SecondaryDestination.Artist -> ArtistTopBarRoute(
            artistEntryKey = currentEntry.uiStateKey(),
            artist = current
        )
        is SecondaryDestination.ArtistSongs -> artistChildTopBarRoute(
            entries = entries,
            parentIdentity = current.parentArtist,
            pathSegments = listOf("全部歌曲")
        )
        is SecondaryDestination.ArtistAlbums -> artistChildTopBarRoute(
            entries = entries,
            parentIdentity = current.parentArtist,
            pathSegments = listOf("全部专辑")
        )
        is SecondaryDestination.ArtistPlaylists -> artistChildTopBarRoute(
            entries = entries,
            parentIdentity = current.parentArtist,
            pathSegments = listOf("全部歌单")
        )
        is SecondaryDestination.Album -> {
            val parentIdentity = current.parentArtist ?: return null
            val parentIndex = entries.dropLast(1).indexOfLast { entry ->
                (entry.destination as? SecondaryDestination.Artist)
                    ?.identity?.stableId == parentIdentity.stableId
            }.takeIf { it >= 0 } ?: return null
            val parentEntry = entries[parentIndex]
            val parentSegments = entries.subList(parentIndex + 1, entries.lastIndex)
                .mapNotNull { entry ->
                    when (entry.destination) {
                        is SecondaryDestination.ArtistAlbums -> "全部专辑"
                        else -> null
                    }
                }
            ArtistTopBarRoute(
                artistEntryKey = parentEntry.uiStateKey(),
                artist = parentEntry.destination as SecondaryDestination.Artist,
                pathEntryKey = currentEntry.uiStateKey(),
                pathSegments = parentSegments + current.title
            )
        }
        else -> null
    }
}

private fun artistChildTopBarRoute(
    entries: List<SecondaryStackEntry>,
    parentIdentity: ArtistDestinationIdentity,
    pathSegments: List<String>
): ArtistTopBarRoute? {
    val currentEntry = entries.lastOrNull() ?: return null
    val parentEntry = entries.dropLast(1).lastOrNull { entry ->
        (entry.destination as? SecondaryDestination.Artist)
            ?.identity?.stableId == parentIdentity.stableId
    } ?: return null
    return ArtistTopBarRoute(
        artistEntryKey = parentEntry.uiStateKey(),
        artist = parentEntry.destination as SecondaryDestination.Artist,
        pathEntryKey = currentEntry.uiStateKey(),
        pathSegments = pathSegments
    )
}

internal fun artistPathIdentity(
    destination: SecondaryDestination?
): ArtistDestinationIdentity? = when (destination) {
    is SecondaryDestination.Artist -> destination.identity
    is SecondaryDestination.ArtistSongs -> destination.parentArtist
    is SecondaryDestination.ArtistAlbums -> destination.parentArtist
    is SecondaryDestination.ArtistPlaylists -> destination.parentArtist
    is SecondaryDestination.Album -> destination.parentArtist
    else -> null
}

/** 仅根据当前实际活动路由解析在线艺术家按需加载需求；返回栈中的不可见页面不产生需求。 */
internal fun activeProviderArtistDemand(
    entry: SecondaryStackEntry?
): ActiveProviderArtistDemand? = activeProviderArtistDemand(
    destination = entry?.destination,
    sessionKey = entry?.id ?: 0L
)

internal fun activeProviderArtistDemand(
    destination: SecondaryDestination?,
    sessionKey: Long = 0L
): ActiveProviderArtistDemand? {
    val (artistIdentity, requirement) = when (destination) {
        is SecondaryDestination.Artist ->
            destination.identity to ProviderArtistWorkRequirement.All
        is SecondaryDestination.ArtistSongs ->
            destination.parentArtist to ProviderArtistWorkRequirement.SongsOnly
        is SecondaryDestination.ArtistAlbums ->
            destination.parentArtist to ProviderArtistWorkRequirement.AlbumsOnly
        is SecondaryDestination.ArtistPlaylists ->
            destination.parentArtist to ProviderArtistWorkRequirement.PlaylistsOnly
        else -> return null
    }
    val providerArtist = artistIdentity as? ArtistDestinationIdentity.Provider ?: return null
    val providerId = providerArtist.providerId.trim().takeIf(String::isNotEmpty) ?: return null
    val artistId = providerArtist.artistId.trim().takeIf(String::isNotEmpty) ?: return null
    return ActiveProviderArtistDemand(
        identity = ProviderEntityIdentity(providerId, artistId),
        requirement = requirement,
        sessionKey = sessionKey
    )
}

/** 仅根据当前实际活动的在线专辑详情页解析曲目按需加载需求。 */
internal fun activeProviderAlbumDemand(
    entry: SecondaryStackEntry?
): ActiveProviderAlbumDemand? = activeProviderAlbumDemand(
    destination = entry?.destination,
    sessionKey = entry?.id ?: 0L
)

internal fun activeProviderAlbumDemand(
    destination: SecondaryDestination?,
    sessionKey: Long = 0L
): ActiveProviderAlbumDemand? {
    val albumDestination = destination as? SecondaryDestination.Album ?: return null
    val providerAlbum = albumDestination.identity as? AlbumDestinationIdentity.Provider ?: return null
    val providerId = providerAlbum.providerId.trim().takeIf(String::isNotEmpty) ?: return null
    val albumId = providerAlbum.albumId.trim().takeIf(String::isNotEmpty) ?: return null
    return ActiveProviderAlbumDemand(
        identity = ProviderEntityIdentity(providerId, albumId),
        sessionKey = sessionKey
    )
}

internal data class SecondaryNavigationState(
    val entries: List<SecondaryStackEntry> = emptyList(),
    private val nextEntryId: Long = 0L
) {
    val currentEntry: SecondaryStackEntry?
        get() = entries.lastOrNull()

    val current: SecondaryDestination?
        get() = currentEntry?.destination

    val previous: SecondaryDestination?
        get() = entries.getOrNull(entries.lastIndex - 1)?.destination

    fun push(destination: SecondaryDestination): SecondaryNavigationState {
        if (current == destination) return this
        return copy(
            entries = entries + SecondaryStackEntry(nextEntryId, destination),
            nextEntryId = nextEntryId + 1L
        )
    }

    fun replaceWith(destination: SecondaryDestination): SecondaryNavigationState {
        if (entries.size == 1 && current == destination) return this
        return copy(
            entries = listOf(SecondaryStackEntry(nextEntryId, destination)),
            nextEntryId = nextEntryId + 1L
        )
    }

    fun pop(): SecondaryNavigationState {
        return if (entries.isEmpty()) this else copy(entries = entries.dropLast(1))
    }
}

/** Keeps page-local saveable UI state out of navigation payload and history. */
internal fun SecondaryStackEntry.uiStateKey(): String {
    return "secondary-entry:$id:${destination.page.name}"
}

/** PageTransition slots must distinguish repeated pushes of the same entity. */
internal fun SecondaryStackEntry.transitionIdentityKey(): Long = id

internal fun enrichProviderArtistByIdentity(
    artist: ProviderArtist,
    navigationState: SecondaryNavigationState = SecondaryNavigationState(),
    searchUiState: GlobalSearchUiState = GlobalSearchUiState()
): ProviderArtist {
    val providerId = artist.identity.providerId.trim()
    val artistId = artist.identity.remoteId.trim()
    if (providerId.isBlank() || artistId.isBlank()) return artist
    val targetIdentity = ProviderEntityIdentity(providerId = providerId, remoteId = artistId)

    val matchedFromSearch = searchUiState.providerCategoryStates.values
        .asSequence()
        .flatMap { it.items.asSequence() }
        .filterIsInstance<ProviderArtist>()
        .firstOrNull { candidate ->
            candidate.identity.providerId.trim() == targetIdentity.providerId &&
                candidate.identity.remoteId.trim() == targetIdentity.remoteId
        }

    val matchedFromNavigation = navigationState.entries
        .asReversed()
        .asSequence()
        .mapNotNull { entry ->
            when (val destination = entry.destination) {
                is SecondaryDestination.Artist -> destination.identity as? ArtistDestinationIdentity.Provider
                is SecondaryDestination.ArtistSongs -> destination.parentArtist as? ArtistDestinationIdentity.Provider
                is SecondaryDestination.ArtistAlbums -> destination.parentArtist as? ArtistDestinationIdentity.Provider
                is SecondaryDestination.ArtistPlaylists -> destination.parentArtist as? ArtistDestinationIdentity.Provider
                is SecondaryDestination.Album -> destination.parentArtist as? ArtistDestinationIdentity.Provider
                else -> null
            }
        }
        .firstOrNull { identity ->
            identity.providerId.trim() == targetIdentity.providerId &&
                identity.artistId.trim() == targetIdentity.remoteId
        }

    return artist.copy(
        artwork = artist.artwork
            ?: matchedFromSearch?.artwork
            ?: matchedFromNavigation?.avatar,
        largeArtwork = artist.largeArtwork
            ?: matchedFromSearch?.largeArtwork
            ?: matchedFromNavigation?.avatar,
        profileMetadata = artist.profileMetadata
            ?: matchedFromSearch?.profileMetadata
            ?: matchedFromNavigation?.profileMetadata,
        songOrder = artist.songOrder
            ?: matchedFromSearch?.songOrder
            ?: matchedFromNavigation?.songOrder
    )
}

internal fun providerArtistDestination(artist: ProviderArtist): SecondaryDestination.Artist? {
    val displayName = artist.title.trim()
    val providerId = artist.identity.providerId.trim()
    val artistId = artist.identity.remoteId.trim()
    if (displayName.isBlank() || providerId.isBlank() || artistId.isBlank()) return null
    return SecondaryDestination.Artist(
        ArtistDestinationIdentity.Provider(
            providerId = providerId,
            artistId = artistId,
            displayName = displayName,
            avatar = artist.preferredProfileArtwork(),
            profileMetadata = artist.profileMetadata?.sanitizedFor(displayName),
            songOrder = artist.songOrder?.displayTitleOrNull()?.let { title ->
                artist.songOrder.copy(title = title)
            }
        )
    )
}

internal fun secondaryDestinationBreadcrumbs(
    current: SecondaryDestination?,
    previous: SecondaryDestination?,
    nestedSegments: List<String>
): List<String> {
    return when (current) {
        is SecondaryDestination.Album -> listOfNotNull(
            current.parentArtist?.displayName
                ?: (previous as? SecondaryDestination.Artist)?.name,
            current.title
        )
        is SecondaryDestination.Playlist -> listOf(current.title)
        is SecondaryDestination.ProviderLikedSongsDetail -> listOf(ProviderLikedSongs.Title)
        is SecondaryDestination.Standard -> nestedSegments
        SecondaryDestination.ExtensionInstall -> emptyList()
        SecondaryDestination.CredentialSources -> listOf(SecondaryPage.CredentialSources.title)
        is SecondaryDestination.CredentialPlatformLogin -> listOf(current.fallbackPlatformName)
        is SecondaryDestination.CredentialLoginExecution -> listOf(current.fallbackMethodTitle)
        is SecondaryDestination.CredentialAccountDetail -> listOf(SecondaryPage.CredentialAccountDetail.title)
        is SecondaryDestination.CredentialSourceEdit -> listOf(SecondaryPage.CredentialSourceEdit.title)
        is SecondaryDestination.ExtensionSettings -> listOf(current.installed.manifest.name)
        is SecondaryDestination.ExtensionConfiguration ->
            listOf(current.installed.manifest.name, SecondaryPage.ExtensionConfiguration.title)
        is SecondaryDestination.ExtensionNetworkAccess -> listOf("网络详情")
        is SecondaryDestination.ExtensionCredentialGrants -> listOf(current.installed.manifest.name, "凭据授权")
        is SecondaryDestination.ExtensionCredentialSourcePicker -> listOf(current.installed.manifest.name, "选择凭据")
        is SecondaryDestination.ArtistSongs,
        is SecondaryDestination.ArtistAlbums,
        is SecondaryDestination.ArtistPlaylists -> emptyList()
        is SecondaryDestination.Artist,
        null -> emptyList()
    }
}

/** Standard secondary paths retain the actual navigation lineage rather than a special title mode. */
internal fun secondaryStackBreadcrumbs(
    entries: List<SecondaryStackEntry>,
    settingsPathSegments: List<String>
): List<String> {
    val hasExtensionSettings = entries.any { it.destination is SecondaryDestination.ExtensionSettings }
    return entries.flatMap { entry ->
        when (val destination = entry.destination) {
            is SecondaryDestination.Standard -> when (destination.page) {
                SecondaryPage.Settings -> listOf(destination.page.title) + settingsPathSegments
                SecondaryPage.CredentialSources -> listOf(destination.page.title)
                else -> emptyList()
            }
            is SecondaryDestination.CredentialSources -> listOf(destination.page.title)
            is SecondaryDestination.CredentialPlatformLogin -> listOf(destination.fallbackPlatformName)
            is SecondaryDestination.CredentialLoginExecution -> listOf(destination.fallbackMethodTitle)
            is SecondaryDestination.CredentialAccountDetail -> listOf(destination.page.title)
            is SecondaryDestination.CredentialSourceEdit -> listOf(destination.page.title)
            is SecondaryDestination.ExtensionSettings -> listOf(destination.installed.manifest.name)
            is SecondaryDestination.ExtensionConfiguration ->
                listOf(SecondaryPage.ExtensionConfiguration.title)
            is SecondaryDestination.ExtensionNetworkAccess -> listOf("网络详情")
            is SecondaryDestination.ExtensionCredentialGrants ->
                if (hasExtensionSettings) listOf("凭据授权")
                else listOf(destination.installed.manifest.name, "凭据授权")
            is SecondaryDestination.ExtensionCredentialSourcePicker -> listOf("选择凭据")
            else -> emptyList()
        }
    }
}

/** Online settings and their detail pages keep their full secondary-stack ancestry. */
internal fun List<SecondaryStackEntry>.usesOnlineSettingsBreadcrumbs(): Boolean {
    val current = lastOrNull()?.destination ?: return false
    val hasSettingsEntry = any { entry ->
        (entry.destination as? SecondaryDestination.Standard)?.page == SecondaryPage.Settings
    }
    val hasExtensionSettings = any { entry ->
        entry.destination is SecondaryDestination.ExtensionSettings
    }
    val hasCredentialSources = any { entry ->
        entry.destination == SecondaryDestination.CredentialSources
    }
    return when (current) {
        SecondaryDestination.CredentialSources -> hasSettingsEntry || hasExtensionSettings
        is SecondaryDestination.CredentialPlatformLogin,
        is SecondaryDestination.CredentialLoginExecution,
        is SecondaryDestination.CredentialAccountDetail,
        is SecondaryDestination.CredentialSourceEdit ->
            (hasSettingsEntry || hasExtensionSettings) && hasCredentialSources
        is SecondaryDestination.ExtensionSettings,
        is SecondaryDestination.ExtensionConfiguration,
        is SecondaryDestination.ExtensionNetworkAccess -> hasExtensionSettings
        is SecondaryDestination.ExtensionCredentialGrants,
        is SecondaryDestination.ExtensionCredentialSourcePicker ->
            hasExtensionSettings || ((hasSettingsEntry || hasExtensionSettings) && hasCredentialSources)
        else -> false
    }
}
