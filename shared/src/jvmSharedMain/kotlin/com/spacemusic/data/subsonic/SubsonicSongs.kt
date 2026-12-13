package com.spacemusic.data.subsonic

import com.spacemusic.data.model.ArtistRef
import com.spacemusic.data.model.Song
import com.spacemusic.data.sources.SourceTrackKeys

/**
 * Subsonic rows as the app's own rows — the one place the two vocabularies
 * meet.
 *
 * The app's `Song` was shaped by YouTube, and its `videoId` field is the
 * media id everywhere: the queue, the notification, the like button. A
 * Subsonic track therefore becomes a `Song` whose `videoId` carries the
 * packed source-track form — `src:<serverId>::<trackId>` — the same form
 * every other non-YouTube source uses (see
 * [SourceTrackKeys][com.spacemusic.data.sources.SourceTrackKeys]).
 *
 * That shared form is the whole integration: the queue, the resolver, the
 * quality-upgrade path, Downloads and the cache all already know how to ask
 * a configured source for one of its own track ids, so a Subsonic row plays
 * through the same `spacemusic://source?s=…&t=…` URI every other source's rows
 * play through. A distinct prefix here would have made rows this app could
 * display but never resolve — which is exactly the bug it took playing a
 * restored queue on a real phone to find.
 *
 * Durations: Subsonic speaks seconds; the app speaks `"M:SS"` display text.
 * Converted here once rather than at every call site.
 */
object SubsonicSongs {

    /**
     * How a Subsonic entity rides the app's browse ids. Prefixed so the
     * detail router can tell a Subsonic page from a YouTube one, the same
     * way `VL` marks a YouTube playlist — and declared here, on the row
     * conversion, so a track's own [Song.artistId]/[Song.albumId] carry
     * routable ids from the moment the row is built. The long-press menu
     * opens those pages straight off the row; an unprefixed server id would
     * fall through the router to YouTube and die as a browse that can't
     * answer.
     */
    const val ALBUM_PREFIX = "ndal:"
    const val ARTIST_PREFIX = "ndar:"
    const val PLAYLIST_PREFIX = "ndpl:"
    const val GENRE_PREFIX = "ndgn:"
    const val MOOD_PREFIX = "ndmo:"
    /**
     * A smart playlist kept on this device — one a server without the API
     * for them can't hold, so its rules live here and the synced library is
     * what it is worked out against. Same `nd` family: the page router asks
     * the same repository for it.
     */
    const val LOCAL_SMART_PREFIX = "ndsl:"

    fun albumBrowseId(id: String) = ALBUM_PREFIX + id
    fun artistBrowseId(id: String) = ARTIST_PREFIX + id
    fun playlistBrowseId(id: String) = PLAYLIST_PREFIX + id
    fun genreBrowseId(genre: String) = GENRE_PREFIX + genre
    fun moodBrowseId(mood: String) = MOOD_PREFIX + mood
    /**
     * A mix as something to open: the label its card shows, then the spec
     * that names its tracks — a text to ask AudioMuse, an artist to blend,
     * an album list, the starred songs. See SubsonicRepository.mixSongs.
     */
    const val MIX_PREFIX = "ndmx:"
    private const val MIX_SEPARATOR = "|"
    fun mixBrowseId(label: String, query: String) = MIX_PREFIX + label + MIX_SEPARATOR + query
    /** The `(label, spec)` a mix browse id carries, or null. */
    fun mixOf(browseId: String): Pair<String, String>? {
        if (!browseId.startsWith(MIX_PREFIX)) return null
        val rest = browseId.removePrefix(MIX_PREFIX)
        val cut = rest.indexOf(MIX_SEPARATOR)
        if (cut <= 0) return null
        return rest.substring(0, cut) to rest.substring(cut + 1)
    }

    /** Whether a browse id names something a Subsonic repository can open. */
    fun isSubsonicBrowseId(browseId: String): Boolean =
        browseId.startsWith(ALBUM_PREFIX) ||
            browseId.startsWith(ARTIST_PREFIX) ||
            browseId.startsWith(PLAYLIST_PREFIX) ||
            browseId.startsWith(GENRE_PREFIX) ||
            browseId.startsWith(MOOD_PREFIX) ||
            browseId.startsWith(MIX_PREFIX) ||
            browseId.startsWith(LOCAL_SMART_PREFIX)

    /**
     * The packed id of one track, on one server, as the app's rows carry it —
     * the shared `src:` form every source uses (see [SourceTrackKeys]).
     */
    fun packedId(serverId: String, trackId: String) =
        SourceTrackKeys.PREFIX + serverId + SourceTrackKeys.SEPARATOR + trackId

    /**
     * The `(serverId, trackId)` inside a packed id, or null for anything
     * that isn't one. A `src:` key minted by any source answers here; the
     * caller that needs *this* server's rows checks the serverId against
     * its own config id — see [SubsonicRepository.activeSource].
     */
    fun parsePackedId(videoId: String): Pair<String, String>? = SourceTrackKeys.parse(videoId)

    /**
     * One [SubsonicSong] as the queue's [Song].
     *
     * [serverKey] identifies *which* configured server the row came from —
     * the app supports more than one — and rides inside the packed id, so a
     * queue restored after restart still knows where a track lives.
     *
     * [sourceQuality] mirrors what the module sources say ("LOSSLESS" for a
     * file the server will play bit-exact, "HIGH" otherwise) so the picker
     * that ranks a module's FLAC against YouTube's Opus ranks a Navidrome
     * FLAC the same way.
     */
    fun songOf(row: SubsonicSong, serverKey: String, client: SubsonicClient): Song = Song(
        videoId = packedId(serverKey, row.id),
        title = row.title,
        artist = row.artist.orEmpty().ifBlank { "Unknown Artist" },
        thumbnailUrl = row.coverArt?.let { client.coverArtUrl(it, rowArtPxOverride) },
        durationText = row.duration.takeIf { it > 0 }?.let { formatDuration(it) },
        artists = row.artist
            ?.takeIf { it.isNotBlank() }
            ?.let { name -> listOf(ArtistRef(name = name, browseId = row.artistId?.let(::artistBrowseId))) }
            ?: emptyList(),
        // Prefixed so the row's own menu opens the library's pages — see
        // the browse-id builders above.
        artistId = row.artistId?.let(::artistBrowseId),
        albumId = row.albumId?.let(::albumBrowseId),
        albumName = row.album,
        trackNumber = row.track,
        isExplicit = row.explicitStatus?.let { status ->
            when (status.lowercase()) {
                "t" -> true
                "c" -> false
                else -> null
            }
        },
        sourceQuality = if (row.isProbablyLossless()) LOSSLESS else HIGH,
        sourceHiRes = (row.samplingRate ?: 0) > 48_000 || (row.bitDepth ?: 0) > 16,
    )

    /**
     * The same row at stream time: the id the player will resolve, plus the
     * format the server said it would serve. See [SubsonicSource.stream].
     */
    fun streamFormatOf(row: SubsonicSong) = com.spacemusic.data.sources.StreamFormat(
        codec = row.suffix ?: "",
        kbps = row.bitRate,
        sampleRateHz = row.samplingRate,
        bitDepth = row.bitDepth,
    )

    /** The suffixes the API documents as lossless encodings. */
    private val LOSSLESS_SUFFIXES = setOf("flac", "alac", "wav", "aiff", "ape", "wv", "dsf", "dff")

    private fun SubsonicSong.isProbablyLossless(): Boolean =
        suffix?.lowercase() in LOSSLESS_SUFFIXES

    /** Seconds as the app's display text — the one duration form the UI reads. */
    fun formatDuration(seconds: Int): String {
        val total = seconds.coerceAtLeast(0)
        val h = total / 3_600
        val m = (total % 3_600) / 60
        val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    /**
     * The artwork size a list row draws at — kept beside the conversion so
     * every row asks the server for the same copy and Coil can share one
     * cache entry per cover instead of one per row height.
     *
     * [rowArtPxOverride] lets the app raise the ask: null serves the cover
     * at its full resolution (the size parameter is dropped entirely). The
     * size rides in the URL, so a cover already cached at the small size is
     * a different cache key at the large one — it is fetched again only when
     * it is next displayed, which is exactly how a high-quality setting and
     * a "Wi-Fi only" variant want to behave.
     */
    const val ROW_ART_PX = 300

    @Volatile
    var rowArtPxOverride: Int? = null

    /** The app's tier strings, spelled as the module sources spell them. */
    const val LOSSLESS = "LOSSLESS"
    const val HIGH = "HIGH"
}
