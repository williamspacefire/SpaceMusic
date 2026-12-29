package com.spacemusic.data.subsonic

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The wire objects of the Subsonic API, as this app consumes them.
 *
 * The API is not one schema but a family of them: any endpoint may answer with
 * an error object instead of the thing asked for, and every field of interest
 * is optional in practice because servers fill in what their scanner managed
 * to read and leave the rest out. Everything is therefore defaulted — an
 * absent field reads as empty rather than failing the whole decode, which on
 * this API would take one untagged genre down with it.
 *
 * Only what this app shows or plays is modelled. Fields the server sends that
 * nothing reads (userRating, musicBrainzId, replayGain…) are ignored by the
 * `ignoreUnknownKeys` Json and never named here — a row object that carries a
 * dozen fields the UI cannot draw is not a model, it is a transcription.
 *
 * Compatibility: written against Subsonic 1.16.1 as Navidrome 0.64 implements
 * it, and exercised against a live server. Every endpoint used here is from
 * the 1.16.1 surface; the OpenSubsonic extras Navidrome adds (bitDepth,
 * samplingRate on a song row) are read when present and defaulted elsewhere.
 */
@Serializable
data class SubsonicResponse(
    /** "ok" or "failed" — the envelope of every call this app makes. */
    val status: String = "",
    /** The server's own version string, on the ping envelope. Display-only. */
    val version: String? = null,
    /** What the server calls itself ("navidrome", "airsonic", …). Display-only. */
    val type: String? = null,
    /** Present only when status is "failed" — see [SubsonicError]. */
    val error: SubsonicError? = null,
    val artist: SubsonicArtist? = null,
    val artists: SubsonicArtists? = null,
    val album: SubsonicAlbum? = null,
    /** getAlbumList2's payload — named as the API names it, or no list would ever arrive. */
    @SerialName("albumList2") val albumList2: SubsonicAlbumList? = null,
    val song: SubsonicSong? = null,
    /** getRandomSongs' payload — named as the API names it, see [albumList2]. */
    @SerialName("randomSongs") val randomSongs: SubsonicSongList? = null,
    /** getSongsByGenre's payload — named as the API names it, see [albumList2]. */
    @SerialName("songsByGenre") val songsByGenre: SubsonicSongList? = null,
    val playlists: SubsonicPlaylists? = null,
    val playlist: SubsonicPlaylistWithInfo? = null,
    val genres: SubsonicGenres? = null,
    val searchResult3: SubsonicSearch3? = null,
    val similarSongs: SubsonicSongList? = null,
    val similarSongs2: SubsonicSongList? = null,
    val starred2: SubsonicStarred2? = null,
    /** getArtistInfo2's payload — the modern form of getArtistInfo. */
    val artistInfo2: SubsonicArtistInfo? = null,
    /** getAlbumInfo2's payload. */
    val albumInfo: SubsonicAlbumInfo? = null,
    /** getArtistInfo's payload, the legacy form. Same shape, older servers. */
    val artistInfo: SubsonicArtistInfo? = null,
    /** getOpenSubsonicExtensions' payload; absent on servers that predate it. */
    val openSubsonicExtensions: List<SubsonicExtension>? = null,
)

/** One OpenSubsonic extension a server supports. */
@Serializable
data class SubsonicExtension(val name: String = "")

@Serializable
data class SubsonicError(
    val code: Int = 0,
    val message: String = "",
)

/**
 * The artist index: the "Artists" page of a Subsonic server, one entry per
 * letter. The ids here are the browse ids of the app's artist pages.
 */
@Serializable
data class SubsonicArtists(
    @SerialName("lastModified") val lastModified: Long? = null,
    val ignoredArticles: String? = null,
    val index: List<SubsonicArtistIndex> = emptyList(),
)

@Serializable
data class SubsonicArtistIndex(
    val name: String = "",
    val artist: List<SubsonicArtist> = emptyList(),
)

/** One artist, in an index or on their own page. */
@Serializable
data class SubsonicArtist(
    val id: String = "",
    val name: String = "",
    /** Artwork id, not a URL — see [SubsonicRepository.coverArtUrl]. */
    val coverArt: String? = null,
    val albumCount: Int = 0,
    /** OpenSubsonic: the artist's own picture, when the server has one. */
    val artistImageUrl: String? = null,
    /** The artist's albums, on the getArtist page. */
    val album: List<SubsonicAlbum> = emptyList(),
)

/** getArtistInfo / getArtistInfo2's payload, which is artist biography plus similar names. */
@Serializable
data class SubsonicArtistInfo(
    val biography: String? = null,
    val musicBrainzId: String? = null,
    val lastFmUrl: String? = null,
    val smallImageUrl: String? = null,
    val mediumImageUrl: String? = null,
    val largeImageUrl: String? = null,
)

/** getAlbumInfo2's payload: what the server's own sources wrote about an album. */
@Serializable
data class SubsonicAlbumInfo(
    /** Prose, with HTML in it. */
    val notes: String? = null,
    val lastFmUrl: String? = null,
)

/**
 * getAlbum's payload read for who made each track, and nothing else. Apart
 * from [SubsonicSong] because that one is kept for every song of the library,
 * and the names on a record weigh more than the rest of its rows together.
 */
@Serializable
data class SubsonicAlbumCredits(val album: Album = Album()) {
    @Serializable
    data class Album(val song: List<Song> = emptyList())

    @Serializable
    data class Song(val id: String = "", val contributors: List<Contributor>? = null)

    @Serializable
    data class Contributor(
        /** "composer", "producer", "performer"… */
        val role: String = "",
        /** What a performer played. */
        val subRole: String? = null,
        val artist: Artist? = null,
    )

    @Serializable
    data class Artist(val id: String? = null, val name: String = "")
}

/** getStarred2's payload — only the songs are used, by the library's liked row. */
@Serializable
data class SubsonicStarred2(
    val song: List<SubsonicSong> = emptyList(),
    val album: List<SubsonicAlbum> = emptyList(),
    val artist: List<SubsonicArtist> = emptyList(),
)

/** One album, in a list or on its own page. */
@Serializable
data class SubsonicAlbum(
    val id: String = "",
    val name: String = "",
    val artist: String = "",
    val artistId: String? = null,
    val coverArt: String? = null,
    val songCount: Int = 0,
    /** Seconds, not text — the only place the API speaks numerically. */
    val duration: Int = 0,
    val created: String? = null,
    val year: Int? = null,
    val genre: String? = null,
    /** The album's tracks, on the getAlbum page. */
    val song: List<SubsonicSong> = emptyList(),
    // OpenSubsonic, from here on: what the files' tags say of the release.
    // Absent on servers that don't answer them.
    /** The MusicBrainz id of this release — the edition, not the album in all its editions. */
    val musicBrainzId: String? = null,
    /** When the album first came out, whichever edition this is. */
    val originalReleaseDate: SubsonicDate? = null,
    /** When this edition came out. */
    val releaseDate: SubsonicDate? = null,
    /** The names of the discs that have one. */
    val discTitles: List<SubsonicDisc>? = null,
    /** "Album", "EP", "Single", "Live"… */
    val releaseTypes: List<String>? = null,
    val recordLabels: List<SubsonicLabel>? = null,
    /** Which edition this is, in the tagger's words: "Deluxe Edition", "2011 remaster". */
    val version: String? = null,
) {
    /**
     * The row without what says nothing of the tracks. Compared by it, a
     * library synced before these fields were read is not read whole again
     * for having them now.
     */
    fun withoutRelease(): SubsonicAlbum = copy(
        musicBrainzId = null, originalReleaseDate = null, releaseDate = null, discTitles = null,
        releaseTypes = null, recordLabels = null, version = null,
    )
}

/** A date as far as the tags know it: the year alone, often enough. */
@Serializable
data class SubsonicDate(
    val year: Int? = null,
    val month: Int? = null,
    val day: Int? = null,
)

/** The name of one of an album's discs. */
@Serializable
data class SubsonicDisc(
    val disc: Int = 0,
    val title: String = "",
)

@Serializable
data class SubsonicLabel(val name: String = "")

/** Wrapper of getAlbumList2 — kept because `album` collides with the single-album field above. */
@Serializable
data class SubsonicAlbumList(
    val album: List<SubsonicAlbum> = emptyList(),
)

/**
 * One playable track, anywhere the API returns one.
 *
 * [suffix] is what the server stores ("flac", "mp3"…); [contentType] is its
 * MIME type. Both are read where the source wants to describe a stream to the
 * player, because the player's format display keys on the codec.
 */
@Serializable
data class SubsonicSong(
    val id: String = "",
    val parent: String? = null,
    @SerialName("isDir") val isDir: Boolean = false,
    val title: String = "",
    val album: String? = null,
    val albumId: String? = null,
    val artist: String? = null,
    val artistId: String? = null,
    val track: Int? = null,
    val year: Int? = null,
    val genre: String? = null,
    val coverArt: String? = null,
    val size: Long? = null,
    val contentType: String? = null,
    val suffix: String? = null,
    val duration: Int = 0,
    val bitRate: Int? = null,
    val path: String? = null,
    val discNumber: Int? = null,
    /**
     * OpenSubsonic: bit depth of the stored file. Absent on servers that
     * don't scan it; null reads as "not stated", same as YouTube's rows.
     */
    val bitDepth: Int? = null,
    /** OpenSubsonic: sample rate in Hz, same presence rules as [bitDepth]. */
    val samplingRate: Int? = null,
    /** Navidrome: explicitness of the track, "t"/"f"/"c" (clean). */
    val explicitStatus: String? = null,
    /** How many times the library has played this track — the server's own count. */
    val playCount: Long? = null,
    /**
     * When the listener starred this track, as the API's ISO 8601 timestamp —
     * absent on a track that isn't starred. A date, not a flag: read it as
     * "starred" by its presence, since a Boolean here would fail the whole
     * response the first time a starred track came back in one.
     */
    val starred: String? = null,
    /**
     * When this listener last played the track, as the API's ISO 8601
     * timestamp — the server's own per-user accounting. Absent until the
     * account has played it, and on servers that don't keep it. This is what
     * lets Recents carry plays made in another player on the same account.
     */
    val played: String? = null,
)

@Serializable
data class SubsonicSongList(
    val song: List<SubsonicSong> = emptyList(),
)

/** The playlists picker, and one playlist with its entries. */
@Serializable
data class SubsonicPlaylists(
    val playlist: List<SubsonicPlaylist> = emptyList(),
)

@Serializable
data class SubsonicPlaylist(
    val id: String = "",
    val name: String = "",
    val comment: String? = null,
    val owner: String? = null,
    val songCount: Int = 0,
    val duration: Int = 0,
    val public: Boolean = false,
    val coverArt: String? = null,
    val changed: String? = null,
    /** True when the signed-in user cannot edit this playlist — shown on the row. */
    val readOnly: Boolean? = null,
)

/** getPlaylist's answer: the [SubsonicPlaylist] header fields plus the tracks. */
@Serializable
data class SubsonicPlaylistWithInfo(
    val id: String = "",
    val name: String = "",
    val comment: String? = null,
    val owner: String? = null,
    val songCount: Int = 0,
    val duration: Int = 0,
    val public: Boolean = false,
    val coverArt: String? = null,
    val changed: String? = null,
    val readOnly: Boolean? = null,
    val entry: List<SubsonicSong> = emptyList(),
)

@Serializable
data class SubsonicGenres(
    val genre: List<SubsonicGenre> = emptyList(),
)

@Serializable
data class SubsonicGenre(
    /** The value is the genre's name — "value", not "name", is this API's quirk. */
    val value: String = "",
    val songCount: Int = 0,
    val albumCount: Int = 0,
)

/** search3's mixed answer: every list is independently optional server-side. */
@Serializable
data class SubsonicSearch3(
    val song: List<SubsonicSong> = emptyList(),
    val artist: List<SubsonicArtist> = emptyList(),
    val album: List<SubsonicAlbum> = emptyList(),
)
