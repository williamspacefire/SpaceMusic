package com.spacemusic.data.albums

import com.spacemusic.data.albums.MusicBrainz.plain
import com.spacemusic.data.model.AlbumQuality.Tier
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicSong
import java.util.Locale
import kotlin.math.abs

/**
 * What the library is made of, and what of it could do with mending: tags
 * left empty, albums with holes in them, songs there twice.
 *
 * Read off the copy of the library on the phone, so it asks nobody and works
 * with no network. It only points: the files are the server's to change.
 */
object LibraryHealth {

    enum class Issue {
        NO_GENRE, NO_YEAR, NO_TRACK, NO_ARTIST, NO_ALBUM, FILE_NAME,
        GAPS, REPEATED, LOW_BITRATE, UNREAD;

        /** A tag that is empty or not one, against something amiss with the files. */
        val isTag: Boolean get() = this < GAPS
    }

    /** One album with [issue]'s trouble: the songs that have it, or the numbers of those not there. */
    data class Finding(
        val album: SubsonicAlbum,
        val songs: List<SubsonicSong> = emptyList(),
        /** Every song of the album, which then needs no list. */
        val whole: Boolean = false,
        /** "3, 7–9", or "2: 3, 7–9" on a second disc. */
        val missing: String = "",
    )

    data class Report(
        val songs: Int,
        val albums: Int,
        val artists: Int,
        val bytes: Long,
        val seconds: Long,
        /** How many songs of each quality, the best first. Null for those nothing is known of. */
        val quality: List<Pair<Tier?, Int>>,
        val findings: Map<Issue, List<Finding>>,
        /** Songs with a tag amiss, each counted once. */
        val badlyTagged: Int,
    ) {
        /** Songs with [issue], or for [Issue.GAPS] albums. */
        fun count(issue: Issue): Int = findings[issue].orEmpty().let { found -> if (issue == Issue.GAPS) found.size else found.sumOf { it.songs.size } }
    }

    /** Below this a lossy file can be told from the record. */
    private const val LOW_KBPS = 192

    /** Two copies of one recording differ by no more than how they were cut. */
    private const val SAME_SECONDS = 2

    /** Past this a number is a date or an id somebody put in the tag. */
    private const val MOST_TRACKS = 150

    // Navidrome's own words for an empty tag, and other servers'.
    private val unknown = Regex("[\\[(<]?\\s*unknown(\\s+(artist|album))?\\s*[\\])>]?", RegexOption.IGNORE_CASE)
    private val fileName = Regex("^\\d{1,3}\\s*[-._]\\s+\\S.*|^\\d{2}\\s*[-_.]\\s*\\p{L}.*|.*\\.(mp3|flac|m4a|ogg|opus|wav|wma|ape|aac)$", RegexOption.IGNORE_CASE)

    fun of(albums: List<SubsonicAlbum>, songsOf: (String) -> List<SubsonicSong>): Report {
        val shelves = albums.map { it to songsOf(it.id) }
        val songs = shelves.flatMap { it.second }.distinctBy { it.id }
        val repeated = repeated(shelves)
        val findings = Issue.entries.associateWith { issue ->
            shelves.mapNotNull { (album, own) ->
                if (issue == Issue.GAPS) return@mapNotNull gaps(own).takeIf { it.isNotEmpty() }?.let { Finding(album, missing = it) }
                val hit = own.filter { song -> if (issue == Issue.REPEATED) song.id in repeated else has(song, issue) }
                if (hit.isEmpty()) null else Finding(album, hit, whole = hit.size == own.size && own.size > 1)
            }.sortedWith(compareBy({ it.album.artist.lowercase() }, { it.album.name.lowercase() }))
        }.filterValues { it.isNotEmpty() }
        val tiers = songs.groupingBy(AlbumQualityReader::tierOf).eachCount()
        return Report(
            songs = songs.size,
            albums = albums.size,
            artists = albums.mapNotNull { it.artistId ?: it.artist.takeIf(String::isNotBlank) }.distinct().size,
            bytes = songs.sumOf { it.size ?: 0L },
            seconds = songs.sumOf { it.duration.toLong() },
            quality = (Tier.entries + null).mapNotNull { tier -> tiers[tier]?.let { tier to it } },
            findings = findings,
            badlyTagged = songs.count { song -> Issue.entries.any { it.isTag && has(song, it) } },
        )
    }

    internal fun has(song: SubsonicSong, issue: Issue): Boolean = when (issue) {
        Issue.NO_GENRE -> song.genre.isNullOrBlank()
        Issue.NO_YEAR -> (song.year ?: 0) <= 0
        Issue.NO_TRACK -> (song.track ?: 0) <= 0
        Issue.NO_ARTIST -> song.artist.isUnknown()
        Issue.NO_ALBUM -> song.album.isUnknown()
        Issue.FILE_NAME -> song.title.isBlank() || fileName.matches(song.title.trim())
        Issue.LOW_BITRATE -> song.bitRate?.let { it in 1 until LOW_KBPS } == true && AlbumQualityReader.tierOf(song) == Tier.LOSSY
        Issue.UNREAD -> song.duration <= 0
        Issue.GAPS, Issue.REPEATED -> false
    }

    private fun String?.isUnknown() = isNullOrBlank() || unknown.matches(trim())

    /** The track numbers skipped, disc by disc. The end of an album cannot be known this way, only its middle. */
    internal fun gaps(songs: List<SubsonicSong>): String {
        val discs = songs.filter { (it.track ?: 0) in 1..MOST_TRACKS }.groupBy { it.discNumber ?: 1 }.toSortedMap()
        return discs.mapNotNull { (disc, own) ->
            val there = own.mapTo(HashSet()) { it.track!! }
            val gone = (1..there.max()).filter { it !in there }
            if (gone.isEmpty()) return@mapNotNull null
            val spans = gone.fold(emptyList<IntRange>()) { spans, number ->
                if (spans.lastOrNull()?.last == number - 1) spans.dropLast(1) + listOf(spans.last().first..number) else spans + listOf(number..number)
            }.joinToString(", ") { if (it.first == it.last) "${it.first}" else "${it.first}–${it.last}" }
            if (discs.size > 1) "$disc: $spans" else spans
        }.joinToString(" · ")
    }

    /**
     * The songs that are in the library twice as the same recording: by one
     * artist, on one album in any of its editions, and as long as each other.
     * A song on its album and on a best-of is not one of them.
     */
    private fun repeated(shelves: List<Pair<SubsonicAlbum, List<SubsonicSong>>>): Set<String> =
        shelves.flatMap { (album, own) -> own.filter { it.duration > 0 }.map { AlbumNames.key(album) to it } }
            .groupBy { (album, song) -> Triple(album, song.artistId ?: song.artist, song.title.plain().ifEmpty { song.title.trim() }.lowercase(Locale.ROOT)) }
            .values.filter { it.size > 1 }
            .flatMap { same ->
                val songs = same.map { it.second }
                songs.filter { song -> songs.any { it.id != song.id && abs(it.duration - song.duration) <= SAME_SECONDS } }
            }
            .mapTo(HashSet()) { it.id }
}
