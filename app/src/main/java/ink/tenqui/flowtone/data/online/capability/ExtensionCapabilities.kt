package ink.tenqui.flowtone.data.online.capability

enum class AtomicCapabilityId(val value: String) {
    SearchSongPage("search.song.page"),
    SearchAlbumPage("search.album.page"),
    SearchPlaylistPage("search.playlist.page"),
    SearchArtistPage("search.artist.page"),
    SearchLandingGet("search.landing.get"),
    CatalogSongsList("catalog.songs.list"),
    CatalogAlbumsList("catalog.albums.list"),
    AlbumSongsRead("album.songs.read"),
    ArtistSongsList("artist.songs.list"),
    ArtistAlbumsList("artist.albums.list"),
    ArtistPlaylistsList("artist.playlists.list"),
    PlaylistSongsRead("playlist.songs.read"),
    UserPlaylistsList("user.playlists.list"),
    UserLikedSongsList("user.liked.songs.list"),
    UserLikedSongsCheck("user.liked.songs.check"),
    UserLikedSongsWrite("user.liked.songs.write"),
    HomePlaylistRecommendationsGet("home.playlist.recommendations.get"),
    SongPersistentResolve("song.persistent.resolve"),
    PlaybackResourceResolve("playback.resource.resolve"),
    ArtistAvatarLookup("artist.avatar.lookup"),
    ArtistMetadataLookup("artist.metadata.lookup");

    companion object {
        fun fromValue(value: String): AtomicCapabilityId? = entries.firstOrNull { it.value == value }
    }
}

enum class AtomicCapabilityGroup {
    SearchAndDiscovery,
    Catalog,
    Playlist,
    Playback,
    Artist
}

data class AtomicCapabilityDefinition(
    val id: AtomicCapabilityId,
    val group: AtomicCapabilityGroup,
    val label: String,
    val description: String? = null,
    val order: Int
)

object AtomicCapabilityDefinitions {
    val all: List<AtomicCapabilityDefinition> = listOf(
        AtomicCapabilityDefinition(
            AtomicCapabilityId.SearchSongPage,
            AtomicCapabilityGroup.SearchAndDiscovery,
            "搜索歌曲",
            order = 10
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.SearchAlbumPage,
            AtomicCapabilityGroup.SearchAndDiscovery,
            "搜索专辑",
            order = 20
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.SearchPlaylistPage,
            AtomicCapabilityGroup.SearchAndDiscovery,
            "搜索歌单",
            order = 30
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.SearchArtistPage,
            AtomicCapabilityGroup.SearchAndDiscovery,
            "搜索歌手",
            order = 40
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.SearchLandingGet,
            AtomicCapabilityGroup.SearchAndDiscovery,
            "获取搜索首页",
            order = 50
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.HomePlaylistRecommendationsGet,
            AtomicCapabilityGroup.SearchAndDiscovery,
            "获取首页歌单推荐",
            order = 55
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.CatalogSongsList,
            AtomicCapabilityGroup.Catalog,
            "浏览歌曲目录",
            order = 60
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.CatalogAlbumsList,
            AtomicCapabilityGroup.Catalog,
            "浏览专辑目录",
            order = 70
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.AlbumSongsRead,
            AtomicCapabilityGroup.Catalog,
            "读取专辑歌曲",
            order = 72
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.PlaylistSongsRead,
            AtomicCapabilityGroup.Playlist,
            "读取歌单歌曲",
            order = 80
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.UserPlaylistsList,
            AtomicCapabilityGroup.Playlist,
            "读取用户歌单",
            order = 85
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.UserLikedSongsList,
            AtomicCapabilityGroup.Playlist,
            "读取账号喜欢的歌曲",
            order = 86
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.UserLikedSongsCheck,
            AtomicCapabilityGroup.Playlist,
            "查询歌曲喜欢状态",
            order = 87
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.UserLikedSongsWrite,
            AtomicCapabilityGroup.Playlist,
            "修改歌曲喜欢状态",
            order = 88
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.SongPersistentResolve,
            AtomicCapabilityGroup.Playback,
            "恢复已保存歌曲",
            order = 90
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.PlaybackResourceResolve,
            AtomicCapabilityGroup.Playback,
            "获取播放资源",
            order = 100
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.ArtistAvatarLookup,
            AtomicCapabilityGroup.Artist,
            "查找歌手头像",
            order = 110
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.ArtistSongsList,
            AtomicCapabilityGroup.Artist,
            "读取歌手歌曲",
            order = 112
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.ArtistAlbumsList,
            AtomicCapabilityGroup.Artist,
            "读取歌手专辑",
            order = 114
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.ArtistPlaylistsList,
            AtomicCapabilityGroup.Artist,
            "读取歌手歌单",
            order = 116
        ),
        AtomicCapabilityDefinition(
            AtomicCapabilityId.ArtistMetadataLookup,
            AtomicCapabilityGroup.Artist,
            "查找歌手资料",
            order = 120
        )
    )

    private val byId = all.associateBy(AtomicCapabilityDefinition::id)

    fun get(id: AtomicCapabilityId): AtomicCapabilityDefinition = requireNotNull(byId[id])
}

data class CanonicalAtomicCapabilitySet(
    val values: Set<AtomicCapabilityId>
) {
    operator fun contains(id: AtomicCapabilityId): Boolean = id in values

    companion object {
        val Empty = CanonicalAtomicCapabilitySet(emptySet())

        fun of(vararg values: AtomicCapabilityId): CanonicalAtomicCapabilitySet =
            CanonicalAtomicCapabilitySet(values.toSet())
    }
}

enum class SummaryCapabilityId {
    SearchAndDiscovery,
    Playback,
    Artist,
    Album,
    Playlist
}

enum class SummaryCapabilityStatus {
    Supported,
    Partial,
    Unsupported
}

data class SummaryCapabilityDefinition(
    val id: SummaryCapabilityId,
    val label: String,
    val coreRequirements: List<Set<AtomicCapabilityId>>,
    val optionalCapabilities: Set<AtomicCapabilityId>
) {
    val relatedCapabilities: Set<AtomicCapabilityId> =
        coreRequirements.flatten().toSet() + optionalCapabilities
}

data class SummaryCapability(
    val id: SummaryCapabilityId,
    val label: String,
    val status: SummaryCapabilityStatus
)

object SummaryCapabilityDefinitions {
    val all: List<SummaryCapabilityDefinition> = listOf(
        SummaryCapabilityDefinition(
            id = SummaryCapabilityId.SearchAndDiscovery,
            label = "搜索与发现",
            coreRequirements = listOf(setOf(AtomicCapabilityId.SearchSongPage)),
            optionalCapabilities = setOf(
                AtomicCapabilityId.SearchAlbumPage,
                AtomicCapabilityId.SearchPlaylistPage,
                AtomicCapabilityId.SearchArtistPage,
                AtomicCapabilityId.SearchLandingGet
            )
        ),
        SummaryCapabilityDefinition(
            id = SummaryCapabilityId.Playback,
            label = "歌曲播放",
            coreRequirements = listOf(setOf(AtomicCapabilityId.PlaybackResourceResolve)),
            optionalCapabilities = setOf(
                AtomicCapabilityId.SongPersistentResolve,
                AtomicCapabilityId.CatalogSongsList
            )
        ),
        SummaryCapabilityDefinition(
            id = SummaryCapabilityId.Artist,
            label = "歌手",
            coreRequirements = listOf(
                setOf(
                    AtomicCapabilityId.ArtistAvatarLookup,
                    AtomicCapabilityId.ArtistMetadataLookup,
                    AtomicCapabilityId.ArtistSongsList,
                    AtomicCapabilityId.ArtistAlbumsList,
                    AtomicCapabilityId.ArtistPlaylistsList
                )
            ),
            optionalCapabilities = setOf(AtomicCapabilityId.SearchArtistPage)
        ),
        SummaryCapabilityDefinition(
            id = SummaryCapabilityId.Album,
            label = "专辑",
            coreRequirements = listOf(
                setOf(
                    AtomicCapabilityId.SearchAlbumPage,
                    AtomicCapabilityId.CatalogAlbumsList
                )
            ),
            optionalCapabilities = setOf(
                AtomicCapabilityId.AlbumSongsRead,
                AtomicCapabilityId.CatalogSongsList,
                AtomicCapabilityId.ArtistAlbumsList
            )
        ),
        SummaryCapabilityDefinition(
            id = SummaryCapabilityId.Playlist,
            label = "歌单",
            coreRequirements = listOf(
                setOf(AtomicCapabilityId.SearchPlaylistPage),
                setOf(AtomicCapabilityId.PlaylistSongsRead)
            ),
            optionalCapabilities = setOf(
                AtomicCapabilityId.UserPlaylistsList,
                AtomicCapabilityId.UserLikedSongsList,
                AtomicCapabilityId.HomePlaylistRecommendationsGet,
                AtomicCapabilityId.ArtistPlaylistsList
            )
        )
    )
}

object SummaryCapabilityAggregator {
    fun aggregate(capabilities: CanonicalAtomicCapabilitySet): List<SummaryCapability> =
        SummaryCapabilityDefinitions.all.map { definition ->
            val hasRelatedCapability = definition.relatedCapabilities.any { it in capabilities }
            val supportsEveryCoreGroup = definition.coreRequirements.all { alternatives ->
                alternatives.any { it in capabilities }
            }
            val status = when {
                !hasRelatedCapability -> SummaryCapabilityStatus.Unsupported
                supportsEveryCoreGroup -> SummaryCapabilityStatus.Supported
                else -> SummaryCapabilityStatus.Partial
            }
            SummaryCapability(definition.id, definition.label, status)
        }
}
