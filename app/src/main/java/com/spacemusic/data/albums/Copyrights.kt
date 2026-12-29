package com.spacemusic.data.albums

import com.spacemusic.data.albums.MusicBrainz.encoded
import com.spacemusic.data.albums.MusicBrainz.plain
import com.spacemusic.data.navidrome.NavidromeSongTags
import com.spacemusic.data.subsonic.SubsonicAlbum
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import java.util.Locale
import kotlin.math.abs

/**
 * Whose an album is: the "℗ 2018 …" printed under it.
 *
 * The files' own first. Few carry one, so failing that Apple's shop, which
 * prints it under everything it sells, and then MusicBrainz, where people copy
 * it off the sleeve now and then but nearly always the label.
 */
internal object Copyrights {

    /** [labels] are only looked for where there is no copyright to show: a label is not always the owner. */
    data class Found(val lines: List<String> = emptyList(), val labels: List<String> = emptyList())

    private const val MOST = 3
    private val SIGNS = Regex("[©℗]|copyright", RegexOption.IGNORE_CASE)
    private val SPELLED_C = Regex("\\(c\\)", RegexOption.IGNORE_CASE)
    private val SPELLED_P = Regex("\\(p\\)", RegexOption.IGNORE_CASE)
    private val GAPS = Regex("\\s+")

    /** What the tracks say, each wording once and the commonest first. */
    fun of(songs: List<NavidromeSongTags>): List<String> = songs
        .flatMap { it.tags?.get("copyright").orEmpty().map(::written).filter(String::isNotBlank).distinct() }
        .groupingBy { it }.eachCount().entries
        // Of a collection from many houses, the first few.
        .sortedByDescending { it.value }.take(MOST).map { it.key }

    /** With the sign itself where the file spells it out or leaves it out. */
    private fun written(tag: String): String {
        val text = tag.trim().replace(SPELLED_C, "©").replace(SPELLED_P, "℗").replace(GAPS, " ")
        return if (text.isEmpty() || SIGNS.containsMatchIn(text)) text else "© $text"
    }

    /** The labels that [copyright] doesn't name already. */
    fun unnamed(labels: List<String>, copyright: List<String>): List<String> =
        labels.filter { label -> copyright.none { it.contains(label, ignoreCase = true) } }

    /**
     * What is printed about [album] elsewhere. [groupOf] is its id on
     * MusicBrainz, asked for only when it comes to that. An
     * [java.io.IOException] when nothing was found and somebody could not be
     * asked.
     */
    suspend fun find(album: SubsonicAlbum, groupOf: suspend () -> String?): Found {
        var refused: Exception? = null
        suspend fun <T> trying(block: suspend () -> T?): T? = try {
            block()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            refused = refused ?: failure
            null
        }
        trying { inShop(album) }?.let { return Found(listOf(written(it))) }
        val sleeve = trying { onSleeves(album, groupOf()) }
        if (sleeve != null && sleeve.lines.isNotEmpty()) return sleeve
        // The label alone does, but not for the half year a find is kept if the shop may yet answer.
        refused?.let { throw it }
        return sleeve ?: Found()
    }

    // ── Apple ───────────────────────────────────────────────────────────

    /**
     * Another country's shop has other albums; the American one has the most.
     * But it writes every artist in Latin letters, so a name in others is
     * looked for first where people read them.
     */
    private suspend fun inShop(album: SubsonicAlbum): String? {
        if (album.name.isBlank() || album.artist.isBlank()) return null
        val home = Locale.getDefault().country.lowercase(Locale.ROOT).takeIf { it.length == 2 }
        for (country in listOfNotNull(shopOf(album.artist + album.name), "us", home).distinct()) {
            val seen = offers("search?term=${"${album.artist} ${AlbumNames.base(album.name)}".encoded()}&entity=album&limit=50&country=$country${wording(country)}")
                .filterTo(ArrayList()) { it.text("artistName").orEmpty().sign() == album.artist.sign() }
            choose(album, seen)?.let { (line, sure) -> if (sure) return line }
            // The search misses even famous ones; the artist's own list doesn't.
            val artists = offers("search?term=${album.artist.encoded()}&entity=musicArtist&limit=5&country=$country${wording(country)}")
                .filter { it.text("artistName").orEmpty().sign() == album.artist.sign() }
                .mapNotNull { it.text("artistId") }.take(MOST_NAMESAKES)
            for (artist in artists) {
                seen += offers("lookup?id=${artist.encoded()}&entity=album&limit=200&country=$country${wording(country)}")
            }
            choose(album, seen)?.let { return it.first }
        }
        return null
    }

    /** The country whose shop writes names the way [text] is written; null for Latin letters. */
    private fun shopOf(text: String): String? {
        val scripts = text.filter { it.code > 0x24F && it.isLetter() }.map { Character.UnicodeScript.of(it.code) }.toSet()
        return when {
            Character.UnicodeScript.HIRAGANA in scripts || Character.UnicodeScript.KATAKANA in scripts -> "jp"
            Character.UnicodeScript.HANGUL in scripts -> "kr"
            Character.UnicodeScript.HAN in scripts -> "jp"
            else -> null
        }
    }

    /** Those shops answer in Latin letters too unless told otherwise. */
    private fun wording(country: String) = when (country) { "jp" -> "&lang=ja_jp"; "kr" -> "&lang=ko_kr"; else -> "" }

    private suspend fun offers(question: String): List<JsonObject> =
        MusicBrainz.read("$shop/$question")?.list("results").orEmpty().filterIsInstance<JsonObject>()

    /**
     * The line of the edition most like [album]'s own, and whether it is that
     * one, by its whole name or its year, and not just another of the album's.
     */
    internal fun choose(album: SubsonicAlbum, offers: List<JsonObject>): Pair<String, Boolean>? {
        val names = setOfNotNull(album.name.sign(), album.version?.takeIf { it.isNotBlank() }?.let { "${album.name} $it".sign() })
        val years = setOfNotNull(album.releaseDate?.year, album.year, album.originalReleaseDate?.year)
        return offers.mapNotNull { offer ->
            val line = offer.text("copyright")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = offer.text("collectionName").orEmpty().replace(KIND, "")
            if (AlbumNames.base(name).sign() != AlbumNames.base(album.name).sign()) return@mapNotNull null
            val year = YEAR.find(line)?.value?.toInt()
            Offer(line, name.sign() in names, if (year == null || years.isEmpty()) null else years.minOf { abs(it - year) })
        }.minWithOrNull(compareBy<Offer> { it.off ?: UNKNOWN_YEARS }.thenBy { !it.named })
            ?.let { it.line to ((it.off ?: if (it.named) 0 else UNKNOWN_YEARS) <= 1) }
    }

    /** [off] is how many years [line] is from the library's; null when either tells none. */
    private data class Offer(val line: String, val named: Boolean, val off: Int?)

    /** What two spellings of a name share, or the name itself where it is all signs, as "÷" is. */
    private fun String.sign() = plain().ifEmpty { trim().lowercase(Locale.ROOT) }

    // ── MusicBrainz ─────────────────────────────────────────────────────

    private suspend fun onSleeves(album: SubsonicAlbum, group: String?): Found? {
        if (group == null) return null
        val year = album.releaseDate?.year ?: album.year
        val editions = MusicBrainz.editionsWithOwners(group).sortedWith(
            compareBy<JsonObject> { it.text("id") != album.musicBrainzId }
                .thenBy { edition -> edition.text("date")?.take(4)?.toIntOrNull()?.let { abs(it - (year ?: it)) } ?: UNKNOWN_YEARS },
        )
        return Found(
            lines = listOfNotNull(editions.firstNotNullOfOrNull(::ownersOf)),
            labels = editions.firstNotNullOfOrNull { edition -> labelsOf(edition).takeIf { it.isNotEmpty() } }.orEmpty(),
        )
    }

    /** The owners of the sound, which is what the shops print too, or of the rest. */
    private fun ownersOf(edition: JsonObject): String? {
        val relations = edition.list("relations").filterIsInstance<JsonObject>()
        for ((type, sign) in listOf("phonographic copyright" to "℗", "copyright" to "©")) {
            val owners = relations.filter { it.text("type") == type }
            val names = owners.mapNotNull { (it.obj("label") ?: it.obj("artist"))?.text("name")?.takeIf(String::isNotBlank) }.distinct()
            if (names.isEmpty()) continue
            val year = owners.firstNotNullOfOrNull { it.text("begin")?.take(4)?.takeIf(YEAR::matches) }
            return listOfNotNull(sign, year, names.joinToString(" / ")).joinToString(" ")
        }
        return null
    }

    /** Without "[no label]" and its like. */
    private fun labelsOf(edition: JsonObject): List<String> = edition.list("label-info").filterIsInstance<JsonObject>()
        .mapNotNull { it.obj("label")?.text("name")?.takeIf { name -> name.isNotBlank() && !name.startsWith("[") } }.distinct()

    private val YEAR = Regex("(?:19|20)\\d{2}")

    /** What the shop adds to the name of anything that is no whole album. */
    private val KIND = Regex("\\s+-\\s+(?:EP|Single)$")
    private const val UNKNOWN_YEARS = 100
    private const val MOST_NAMESAKES = 2

    /** Where it is, but for the tests. */
    internal var shop = "https://itunes.apple.com"
}
