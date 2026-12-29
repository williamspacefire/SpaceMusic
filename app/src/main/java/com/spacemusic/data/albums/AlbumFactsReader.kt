package com.spacemusic.data.albums

import com.spacemusic.data.model.AlbumDisc
import com.spacemusic.data.model.AlbumFacts
import com.spacemusic.data.model.ReleaseDay
import com.spacemusic.data.model.ShelfItem
import com.spacemusic.data.remote.Mp4Audio
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicClient
import com.spacemusic.data.subsonic.SubsonicDate
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicSong
import com.spacemusic.data.subsonic.SubsonicSongs

/** Puts together what an album's page says of the release, off the server's row and the synced library. */
object AlbumFactsReader {

    fun of(album: SubsonicAlbum, songs: List<SubsonicSong>, subsonic: SubsonicClient, serverKey: String): AlbumFacts {
        fun card(other: SubsonicAlbum, subtitle: String) = ShelfItem(
            title = other.name,
            subtitle = subtitle,
            thumbnailUrl = other.coverArt?.let { subsonic.coverArtUrl(it) },
            videoId = null,
            browseId = SubsonicSongs.albumBrowseId(other.id),
        )
        val library = SubsonicLibraryCache.cachedAlbums()
        return facts(album, songs, serverKey, AlbumNotebook.read(album.id).files).copy(
            editions = editionsOf(album, library).map { card(it, editionLine(it)) },
            discography = discographyOf(album, library).map { card(it, releasedOn(it)?.year?.toString().orEmpty()) },
        )
    }

    /** The part that is the album's own. */
    internal fun facts(
        album: SubsonicAlbum,
        songs: List<SubsonicSong>,
        serverKey: String,
        files: Map<String, Mp4Audio> = emptyMap(),
    ): AlbumFacts {
        val released = releasedOn(album)
        val titles = album.discTitles.orEmpty().filter { it.title.isNotBlank() }.associate { it.disc to it.title }
        val discs = songs.groupBy { it.discNumber ?: 1 }.toSortedMap()
        return AlbumFacts(
            released = released,
            editionReleased = album.releaseDate?.known()?.takeIf { released != null && it.year != released.year },
            version = album.version?.takeIf { it.isNotBlank() },
            labels = album.recordLabels.orEmpty().map { it.name }.filter { it.isNotBlank() }.distinct(),
            quality = AlbumQualityReader.of(songs, files),
            discs = if (discs.size < 2) emptyList() else discs.map { (number, rows) ->
                AlbumDisc(number, titles[number], rows.map { SubsonicSongs.packedId(serverKey, it.id) })
            },
        )
    }

    private fun releasedOn(album: SubsonicAlbum): ReleaseDay? =
        AlbumDates.dayOf(album)?.let { ReleaseDay(it.year, it.monthValue, it.dayOfMonth) }
            ?: album.originalReleaseDate?.known()
            ?: album.year?.takeIf { it > 0 }?.let { ReleaseDay(it) }

    private fun SubsonicDate.known(): ReleaseDay? =
        year?.takeIf { it > 0 }?.let { ReleaseDay(it, month?.takeIf { m -> m in 1..12 }, day?.takeIf { d -> d in 1..31 }) }

    /** The library's other editions of [album]. */
    internal fun editionsOf(album: SubsonicAlbum, library: List<SubsonicAlbum>): List<SubsonicAlbum> {
        val key = AlbumNames.key(album)
        return library.filter { it.id != album.id && it.artistId == album.artistId && AlbumNames.key(it) == key }
            .sortedBy { it.releaseDate?.year ?: it.year ?: Int.MAX_VALUE }
    }

    /**
     * The artist's albums from the first to the last, one per album whatever
     * its editions — the open one standing for its own. Empty when [album] is
     * all there is. Singles and EPs have the artist's page.
     */
    internal fun discographyOf(album: SubsonicAlbum, library: List<SubsonicAlbum>): List<SubsonicAlbum> {
        val artist = album.artistId ?: return emptyList()
        val albums = (listOf(album) + library.filter { it.artistId == artist && it.id != album.id && it.isWholeAlbum() })
            .distinctBy(AlbumNames::key)
        if (albums.size < 2) return emptyList()
        return albums.sortedWith(
            compareBy<SubsonicAlbum> { releasedOn(it)?.year ?: Int.MAX_VALUE }
                .thenBy { releasedOn(it)?.month ?: 0 }
                .thenBy { releasedOn(it)?.day ?: 0 }
                .thenBy { it.name },
        )
    }

    private fun SubsonicAlbum.isWholeAlbum(): Boolean {
        val types = releaseTypes.orEmpty().map { it.lowercase() }
        return if (types.isEmpty()) songCount >= ALBUM_FROM_SONGS else types.none { it == "single" || it == "ep" }
    }

    private fun editionLine(album: SubsonicAlbum): String =
        listOfNotNull(album.version?.takeIf { it.isNotBlank() }, (album.releaseDate?.year ?: album.year)?.toString()).joinToString(" · ")

    /** Untagged, a release this long is taken for an album. */
    internal const val ALBUM_FROM_SONGS = 7
}
