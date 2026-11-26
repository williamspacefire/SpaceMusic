package com.music.bitchord.data.subsonic

import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.Song

/**
 * Subsonic rows as the app's own rows — the one place the two vocabularies
 * meet.
 *
 * The app's `Song` was shaped by YouTube, and its `videoId` field is the
 * media id everywhere: the queue, the notification, the like button. A
 * Subsonic track therefore becomes a `Song` whose `videoId` carries the
 * *packed* form — `"sub:<serverId>::<trackId>"` — so that a row from the
 * server can be asked for by its own id again, the same way the app packs
 * module-source ids (`src:…`). The prefix differs so a Subsonic row can never
 * be mistaken for a module row, whose ids belong to another protocol.
 *
 * Durations: Subsonic speaks seconds; the app speaks `"M:SS"` display text.
 * Converted here once rather than at every call site.
 */
object SubsonicSongs {

    /** How a Subsonic server is named inside a packed track id — see [Song.videoId]. */
    const val ID_PREFIX = "sub:"

    /** The packed id of one track, on one server, as the app's rows carry it. */
    fun packedId(serverId: String, trackId: String) = "$ID_PREFIX$serverId${PACK_SEP}$trackId"

    /** The `(serverId, trackId)` inside a packed id, or null for anything else. */
    fun parsePackedId(videoId: String): Pair<String, String>? {
        if (!videoId.startsWith(ID_PREFIX)) return null
        val body = videoId.removePrefix(ID_PREFIX)
        val at = body.indexOf(PACK_SEP)
        if (at <= 0 || at == body.length - PACK_SEP.length) return null
        return body.substring(0, at) to body.substring(at + PACK_SEP.length)
    }

    private const val PACK_SEP = "::"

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
        thumbnailUrl = row.coverArt?.let { client.coverArtUrl(it, ROW_ART_PX) },
        durationText = row.duration.takeIf { it > 0 }?.let { formatDuration(it) },
        artists = row.artist
            ?.takeIf { it.isNotBlank() }
            ?.let { listOf(ArtistRef(name = it, browseId = row.artistId)) }
            ?: emptyList(),
        artistId = row.artistId,
        albumId = row.albumId,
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
    fun streamFormatOf(row: SubsonicSong) = com.music.bitchord.data.sources.StreamFormat(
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
     */
    const val ROW_ART_PX = 300

    /** The app's tier strings, spelled as the module sources spell them. */
    const val LOSSLESS = "LOSSLESS"
    const val HIGH = "HIGH"
}
