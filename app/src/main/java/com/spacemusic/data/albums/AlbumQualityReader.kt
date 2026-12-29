package com.spacemusic.data.albums

import com.spacemusic.data.model.AlbumQuality
import com.spacemusic.data.model.AlbumQuality.Tier
import com.spacemusic.data.remote.Mp4Audio
import com.spacemusic.data.subsonic.SubsonicSong
import com.spacemusic.data.subsonic.SubsonicSongs
import java.util.Locale
import kotlin.math.roundToInt

/**
 * What an album's files are, by what the server says of each and by what
 * [files], their own headers, say of those the server knows little about.
 *
 * The files as they are stored: a limit set on streaming, or a mobile
 * connection, may still bring down a lighter copy, and the player's own badge
 * is the one that says what is being heard.
 */
internal object AlbumQualityReader {

    private data class Track(val codec: String, val lossless: Boolean, val hiRes: Boolean, val bits: Int?, val hz: Int?, val kbps: Int?, val seconds: Int)

    /**
     * Dolby first, as its own line: it is neither better nor worse than
     * lossless but another thing, and an album may have its songs in both.
     * Empty when the server says nothing of any of [songs], or when what it
     * says could be Dolby and could be not.
     */
    fun of(songs: List<SubsonicSong>, files: Map<String, Mp4Audio> = emptyMap()): List<AlbumQuality> {
        if (songs.any { it.isMp4() && it.header(files) == null && !it.isTold() }) return emptyList()
        val tracks = songs.mapNotNull { read(it, it.header(files)) }
        val atmos = tracks.filter { it.codec in ATMOS }
        val dolby = tracks.filter { it.codec in DOLBY }
        val others = tracks - atmos.toSet() - dolby.toSet()
        fun line(tier: Tier, of: List<Track>) = of.takeIf { it.isNotEmpty() }?.let {
            AlbumQuality(tier, codecsOf(it), kbps = average(it)?.let { rate -> rate..rate }, tracks = it.size.takeIf { count -> count < tracks.size })
        }
        return listOfNotNull(line(Tier.DOLBY_ATMOS, atmos), line(Tier.DOLBY_AUDIO, dolby), others.takeIf { it.isNotEmpty() }?.let(::stereo))
    }

    /** One song's quality, by the server's word alone. Null when that leaves it open. */
    fun tierOf(song: SubsonicSong): Tier? {
        if (song.isMp4() && !song.isTold()) return null
        val track = read(song, null) ?: return null
        return when {
            track.codec in ATMOS -> Tier.DOLBY_ATMOS
            track.codec in DOLBY -> Tier.DOLBY_AUDIO
            track.hiRes -> Tier.HI_RES
            track.lossless -> Tier.LOSSLESS
            else -> Tier.LOSSY
        }
    }

    /** Whether [song]'s own header is still to be read. */
    fun isUnread(song: SubsonicSong, files: Map<String, Mp4Audio>): Boolean = song.isMp4() && song.header(files) == null

    private fun stereo(tracks: List<Track>): AlbumQuality {
        val tier = when {
            // An album is only as good as all of it: one lighter track, and
            // the better name would not be true of what plays next.
            tracks.all { it.hiRes } -> Tier.HI_RES
            tracks.all { it.lossless } -> Tier.LOSSLESS
            tracks.none { it.lossless } -> Tier.LOSSY
            else -> Tier.MIXED
        }
        val rates = tracks.mapNotNull { it.kbps }
        fun <T : Comparable<T>> told(figure: (Track) -> T?) =
            if (tier == Tier.LOSSY || tier == Tier.MIXED) emptyList() else tracks.mapNotNull(figure).distinct().sorted()
        return AlbumQuality(
            tier = tier,
            codecs = codecsOf(tracks),
            bitDepths = told { it.bits },
            sampleRates = told { it.hz },
            kbps = if (tier == Tier.MIXED && rates.isNotEmpty()) rates.min()..rates.max() else average(tracks)?.let { it..it },
        )
    }

    private fun codecsOf(tracks: List<Track>) = tracks.map { it.codec.uppercase(Locale.ROOT) }.distinct()

    /** By how long each track lasts: a short interlude hardly counts. */
    private fun average(tracks: List<Track>): Int? {
        val told = tracks.filter { it.kbps != null }
        if (told.isEmpty()) return null
        val seconds = told.sumOf { it.seconds.toLong() }
        if (seconds <= 0) return told.map { it.kbps!! }.average().roundToInt()
        return (told.sumOf { it.kbps!!.toDouble() * it.seconds } / seconds).roundToInt()
    }

    private fun read(song: SubsonicSong, header: Mp4Audio?): Track? {
        val suffix = song.suffix() ?: return null
        val bits = header?.bitDepth ?: song.bitDepth?.takeIf { it > 0 }
        val kbps = song.bitRate?.takeIf { it > 0 } ?: header?.kbps
        val codec = when {
            !header?.codec.isNullOrEmpty() -> header!!.codec
            // Not read yet, but one of two. ALAC goes past what AAC ever does;
            // the depth alone won't do, as AAC's header says 16 too.
            song.isMp4() && song.isTold() && ((bits ?: 0) > 16 || (kbps ?: 0) > MOST_AAC_KBPS) -> "alac"
            song.isMp4() && song.isTold() && kbps != null -> "aac"
            else -> suffix
        }
        val lossless = SubsonicSongs.streamFormatOf(song.copy(suffix = codec)).isLossless == true || codec in ALSO_LOSSLESS
        return Track(
            codec = codec,
            lossless = lossless,
            // The player's line, see NerdStats.Snapshot.isHiRes.
            hiRes = lossless && ((bits ?: 0) > 16 || (song.samplingRate ?: 0) > 48_000),
            bits = bits,
            hz = song.samplingRate?.takeIf { it > 0 },
            kbps = kbps,
            seconds = song.duration.coerceAtLeast(0),
        )
    }

    private fun SubsonicSong.suffix() = suffix?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
    private fun SubsonicSong.isMp4() = suffix() in MP4
    private fun SubsonicSong.header(files: Map<String, Mp4Audio>) = files[id]?.takeIf { it.size == size }

    /** Whether the server's own figures leave no room for Dolby, which has no such depth and no such rate. */
    private fun SubsonicSong.isTold() = (bitDepth ?: 0) > 16 || samplingRate == 44_100 || samplingRate == 88_200

    /** The player's own rule for what is Atmos, but for the plain kind of [DOLBY], which a header tells apart. */
    private val ATMOS = setOf("eac3-joc", "ac4")
    private val DOLBY = setOf("eac3", "ec3", "ac3")
    private val ALSO_LOSSLESS = setOf("aif", "aifc", "tta", "shn")
    private val MP4 = setOf("m4a", "mp4", "m4b")
    private const val MOST_AAC_KBPS = 512
}
