package com.spacemusic.data.smartplaylist

import com.spacemusic.data.smartplaylist.RuleExpression.Condition
import com.spacemusic.data.smartplaylist.RuleExpression.Group
import com.spacemusic.data.smartplaylist.RuleOperator.AFTER
import com.spacemusic.data.smartplaylist.RuleOperator.BEFORE
import com.spacemusic.data.smartplaylist.RuleOperator.BETWEEN
import com.spacemusic.data.smartplaylist.RuleOperator.CONTAINS
import com.spacemusic.data.smartplaylist.RuleOperator.DOES_NOT_CONTAIN
import com.spacemusic.data.smartplaylist.RuleOperator.ENDS_WITH
import com.spacemusic.data.smartplaylist.RuleOperator.GREATER_THAN
import com.spacemusic.data.smartplaylist.RuleOperator.IN_PLAYLIST
import com.spacemusic.data.smartplaylist.RuleOperator.IN_THE_LAST
import com.spacemusic.data.smartplaylist.RuleOperator.IS
import com.spacemusic.data.smartplaylist.RuleOperator.IS_MISSING
import com.spacemusic.data.smartplaylist.RuleOperator.IS_NOT
import com.spacemusic.data.smartplaylist.RuleOperator.IS_PRESENT
import com.spacemusic.data.smartplaylist.RuleOperator.LESS_THAN
import com.spacemusic.data.smartplaylist.RuleOperator.NOT_IN_PLAYLIST
import com.spacemusic.data.smartplaylist.RuleOperator.NOT_IN_THE_LAST
import com.spacemusic.data.smartplaylist.RuleOperator.STARTS_WITH
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicSong
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.time.LocalDate
import kotlin.random.Random

/**
 * What one field of one track holds, as far as the device can tell. The
 * distinctions are the ones the server's own evaluation turns on — see
 * [SmartPlaylistEvaluator].
 */
sealed interface FieldValue {
    /** No value — a column the server stores as NULL. */
    data object Missing : FieldValue

    data class Text(val value: String) : FieldValue

    /** A list of texts, possibly empty: a track with no genre at all still *has* a genre list. */
    data class Texts(val values: List<String>) : FieldValue

    data class Number(val value: Double) : FieldValue

    data class Flag(val value: Boolean) : FieldValue

    data class Day(val date: LocalDate) : FieldValue
}

/**
 * What evaluating a rule needs to know that isn't on the track's own row —
 * the listener's stars, the album a track belongs to, and what other
 * playlists hold. Supplied by the caller because each lives in a different
 * corner of the synced library.
 *
 * The stars are asked of these rather than read off the row for freshness: a
 * row carries the accounting the last full sync read, while the starred lists
 * are re-read every time the Library page is.
 */
class RuleEnvironment(
    val today: LocalDate = LocalDate.now(),
    val loved: (SubsonicSong) -> Boolean = { false },
    /** When the listener starred the track, as the server's ISO 8601 timestamp. */
    val dateLoved: (SubsonicSong) -> String? = { null },
    val albumOf: (albumId: String) -> SubsonicAlbum? = { null },
    val albumLoved: (SubsonicAlbum) -> Boolean = { false },
    val albumDateLoved: (SubsonicAlbum) -> String? = { null },
    val artistLoved: (artistId: String) -> Boolean = { false },
    val artistDateLoved: (artistId: String) -> String? = { null },
    /** The track ids another playlist holds, by that playlist's id. */
    val playlistTracks: (playlistId: String) -> Set<String> = { emptySet() },
    val random: Random = Random.Default,
)

/**
 * Runs a smart playlist's rules over the synced library — what stands in for
 * the server when there is none behind the playlist.
 *
 * A smart playlist kept on this device (a server with no rules of its own —
 * see `SmartPlaylists`) is worked out here each time it is opened. Each
 * operator is read the way the server reads it, so a playlist means the same
 * wherever it is evaluated:
 *
 * - `is` on a text is exact, while `contains`, `startsWith` and `endsWith`
 *   ignore case — a stored column compared with `=`, a pattern with `LIKE`;
 * - a list of texts (a genre, a credit) satisfies a condition when any of its
 *   values does, and its negations hold for a track that has none at all;
 * - a missing value satisfies no comparison, not even a "is not" — NULL
 *   compared with anything is false — save where the server builds in an
 *   exception: a play count reads as 0 and a love as false, and
 *   `notInTheLast` counts "never" as "not lately".
 */
object SmartPlaylistEvaluator {

    /** Whether one track passes the whole of [rules]. */
    fun matches(rules: SmartRules, song: SubsonicSong, env: RuleEnvironment): Boolean =
        matches(rules.root, song, env)

    /**
     * The tracks that pass, in the rules' order, cut to their limit. The
     * library arrives as a map of albums, in no order at all, so it is put in
     * running order first: two tracks that tie on every sort key must not
     * trade places between one opening and the next.
     */
    fun apply(rules: SmartRules, library: List<SubsonicSong>, env: RuleEnvironment): List<SubsonicSong> {
        val matched = library.sortedWith(RUNNING_ORDER).filter { matches(rules, song = it, env = env) }
        val sorted = sort(rules.effectiveSort, matched, env)
        val kept = rules.countKept(matched.size)
        return sorted.drop(rules.offset).let { if (kept > 0) it.take(kept) else it }
    }

    private fun matches(expression: RuleExpression, song: SubsonicSong, env: RuleEnvironment): Boolean =
        when (expression) {
            is Group -> when (expression.match) {
                RuleMatch.ALL -> expression.items.all { matches(it, song, env) }
                RuleMatch.ANY -> expression.items.any { matches(it, song, env) }
            }

            is Condition -> matches(expression, song, env)
        }

    private fun matches(condition: Condition, song: SubsonicSong, env: RuleEnvironment): Boolean {
        // A playlist reference is not a comparison against a field: the
        // "field" is the argument's own name.
        if (condition.operator == IN_PLAYLIST || condition.operator == NOT_IN_PLAYLIST) {
            val tracks = condition.takeIf { it.field.equals("id", ignoreCase = true) }
                ?.text?.let(env.playlistTracks).orEmpty()
            val inside = song.id in tracks
            return if (condition.operator == IN_PLAYLIST) inside else !inside
        }

        val value = valueOf(song, condition.field, env)
        val wanted = condition.value
        return when (condition.operator) {
            IS -> when (value) {
                is FieldValue.Text -> value.value == wanted.text()
                is FieldValue.Texts -> wanted.text() in value.values
                is FieldValue.Number -> condition.number == value.value
                is FieldValue.Flag -> condition.flag == value.value
                // The server compares the stored text with the day's, so a
                // value carrying a time of day is never equal to it.
                is FieldValue.Day -> false
                FieldValue.Missing -> false
            }

            IS_NOT -> when (value) {
                // A track with nothing in the field isn't "something else":
                // the server's `<>` is false against NULL.
                is FieldValue.Text -> value.value != wanted.text()
                // …but an empty list is, since there is nothing there to be it.
                is FieldValue.Texts -> wanted.text() !in value.values
                is FieldValue.Number -> condition.number != value.value
                is FieldValue.Flag -> condition.flag != value.value
                is FieldValue.Day -> true
                FieldValue.Missing -> false
            }

            // A day on the bound's own day counts as after it: the server
            // compares text, and a stored `2026-12-13 11:07` sorts after the
            // bound `2026-12-13`.
            GREATER_THAN, AFTER -> compare(value, condition.value)?.let {
                it > 0 || (it == 0 && value is FieldValue.Day)
            } == true

            LESS_THAN, BEFORE -> compare(value, condition.value)?.let { it < 0 } == true

            BETWEEN -> boundsHold(value, condition.range)

            CONTAINS, DOES_NOT_CONTAIN, STARTS_WITH, ENDS_WITH -> {
                val needle = condition.text ?: return false
                val holds = when (value) {
                    is FieldValue.Text -> test(value.value, needle, condition.operator)
                    is FieldValue.Texts -> value.values.any { test(it, needle, condition.operator) }
                    else -> false
                }
                holds != (condition.operator == DOES_NOT_CONTAIN)
            }

            IN_THE_LAST, NOT_IN_THE_LAST -> {
                // The server counts whole days back from today and keeps
                // whatever falls on or after that day.
                val days = condition.number ?: return false
                val since = env.today.minusDays(days.toLong())
                val lately = (value as? FieldValue.Day)?.let { !it.date.isBefore(since) } == true
                lately == (condition.operator == IN_THE_LAST)
            }

            IS_MISSING, IS_PRESENT -> {
                // The boolean inverts the check: `isMissing: false` says what
                // `isPresent: true` does.
                val wantedMissing = if (condition.operator == IS_MISSING) condition.flag == true else condition.flag == false
                val missing = when (value) {
                    FieldValue.Missing -> true
                    is FieldValue.Text -> value.value.isEmpty()
                    is FieldValue.Texts -> value.values.isEmpty()
                    else -> false
                }
                missing == wantedMissing
            }

            IN_PLAYLIST, NOT_IN_PLAYLIST -> false
        }
    }

    private fun test(haystack: String, needle: String, operator: RuleOperator): Boolean = when (operator) {
        STARTS_WITH -> haystack.startsWith(needle, ignoreCase = true)
        ENDS_WITH -> haystack.endsWith(needle, ignoreCase = true)
        else -> haystack.contains(needle, ignoreCase = true)
    }

    /** `[low, high]`, both ends inclusive, for a number or a day. */
    private fun boundsHold(value: FieldValue, bounds: List<JsonElement>): Boolean =
        bounds.size == 2 &&
            compare(value, bounds[0])?.let { it >= 0 } == true &&
            compare(value, bounds[1])?.let { it <= 0 } == true

    /**
     * [value] against one bound — negative, zero or positive, or null when the
     * two cannot be ordered, so that no comparison can be read as holding.
     *
     * A text or a flag against "greater than" is something the server would
     * answer in SQLite's own ordering, and that no playlist has a reason to
     * ask for.
     */
    private fun compare(value: FieldValue, bound: JsonElement): Int? {
        val primitive = bound as? JsonPrimitive ?: return null
        return when (value) {
            is FieldValue.Number -> primitive.doubleOrNull?.let { value.value.compareTo(it) }
            is FieldValue.Day -> dayOf(primitive.content)?.let { value.date.compareTo(it) }
            else -> null
        }
    }

    /**
     * The field's value for one track. Only the fields marked `onDevice` have
     * an answer; every other field is [FieldValue.Missing], so a rule on one
     * never holds here — which is why the editor doesn't offer them for a
     * playlist the device evaluates.
     */
    fun valueOf(song: SubsonicSong, fieldId: String, env: RuleEnvironment): FieldValue {
        val album: SubsonicAlbum? by lazy { song.albumId?.let(env.albumOf) }
        return when (fieldId.lowercase()) {
            "title" -> song.title.text()
            "album" -> song.album.text()
            // A credit or a genre is a list of one here: the Subsonic row
            // carries a single string where the server keeps several.
            "artist" -> song.artist.texts()
            "genre" -> song.genre.texts()
            "tracknumber" -> song.track.number()
            "discnumber" -> song.discNumber.number()
            "year" -> song.year.number()
            "hascoverart" -> FieldValue.Flag(!song.coverArt.isNullOrBlank())
            "loved" -> FieldValue.Flag(env.loved(song))
            "dateloved" -> env.dateLoved(song).day()
            // No accounting yet reads as none — the server's own COALESCE.
            "playcount" -> FieldValue.Number((song.playCount ?: 0L).toDouble())
            "lastplayed" -> song.played.day()
            // When a track joined the library is when its album did, as far
            // as the Subsonic API reports either.
            "dateadded", "albumdateadded" -> album?.created.day()
            "albumloved" -> album?.let { FieldValue.Flag(env.albumLoved(it)) } ?: FieldValue.Missing
            "albumdateloved" -> album?.let(env.albumDateLoved).day()
            "albumduration" -> album?.duration.number()
            "albumsongcount" -> album?.songCount.number()
            "artistloved" -> song.artistId?.let { FieldValue.Flag(env.artistLoved(it)) } ?: FieldValue.Missing
            "artistdateloved" -> song.artistId?.let(env.artistDateLoved).day()
            "duration" -> song.duration.number()
            "bitrate" -> song.bitRate.number()
            "bitdepth" -> song.bitDepth.number()
            "samplerate" -> song.samplingRate.number()
            "filetype" -> song.suffix.text()
            "filepath" -> song.path.text()
            "size" -> song.size.number()
            else -> FieldValue.Missing
        }
    }

    /** [songs] in [keys]' order. A `random` key shuffles; the rest sort, stably. */
    private fun sort(keys: List<SortKey>, songs: List<SubsonicSong>, env: RuleEnvironment): List<SubsonicSong> {
        val ordered = keys.filter { it.field != RuleFields.RANDOM }
        // Shuffled first, then stably sorted: a sort that names only `random`
        // stays a shuffle, and one that names it beside real keys costs
        // nothing but its own tie-break.
        val start = if (ordered.size != keys.size) songs.shuffled(env.random) else songs
        if (ordered.isEmpty()) return start
        var by: Comparator<SubsonicSong> = Comparator { _, _ -> 0 }
        ordered.forEach { key ->
            val onKey = Comparator<SubsonicSong> { a, b ->
                rank(valueOf(a, key.field, env), valueOf(b, key.field, env))
            }
            by = by.then(if (key.descending) onKey.reversed() else onKey)
        }
        return start.sortedWith(by)
    }

    /** Negative when [a] sorts before [b] — missing values first, as NULLs do ascending. */
    private fun rank(a: FieldValue, b: FieldValue): Int {
        val ra = a.rank()
        val rb = b.rank()
        if (ra != rb) return ra.compareTo(rb)
        return when (a) {
            is FieldValue.Text -> compareText(a.value, b.text())
            is FieldValue.Texts -> compareText(a.values.firstOrNull().orEmpty(), b.text())
            is FieldValue.Number -> a.value.compareTo((b as? FieldValue.Number)?.value ?: 0.0)
            is FieldValue.Flag -> a.value.compareTo((b as? FieldValue.Flag)?.value ?: false)
            is FieldValue.Day -> a.date.compareTo((b as? FieldValue.Day)?.date ?: a.date)
            FieldValue.Missing -> 0
        }
    }

    /** Where a value sits among values of other kinds — only so ties break the same way every time. */
    private fun FieldValue.rank(): Int = when (this) {
        FieldValue.Missing -> 0
        else -> 1
    }

    private fun compareText(a: String, b: String): Int =
        a.compareTo(b, ignoreCase = true).takeIf { it != 0 } ?: a.compareTo(b)

    /** Albums as a library lists them: artist, album, disc, track. */
    private val RUNNING_ORDER: Comparator<SubsonicSong> =
        compareBy<SubsonicSong> { it.artist.orEmpty().lowercase() }
            .thenBy { it.album.orEmpty().lowercase() }
            .thenBy { it.discNumber ?: 0 }
            .thenBy { it.track ?: 0 }

    private fun String?.text(): FieldValue =
        this?.takeIf { it.isNotBlank() }?.let { FieldValue.Text(it) } ?: FieldValue.Missing

    private fun String?.texts(): FieldValue = FieldValue.Texts(listOfNotNull(this?.takeIf { it.isNotBlank() }))

    private fun Int?.number(): FieldValue = this?.let { FieldValue.Number(it.toDouble()) } ?: FieldValue.Missing

    private fun Long?.number(): FieldValue = this?.let { FieldValue.Number(it.toDouble()) } ?: FieldValue.Missing

    private fun String?.day(): FieldValue = this?.let(::dayOf)?.let { FieldValue.Day(it) } ?: FieldValue.Missing

    private fun FieldValue.text(): String = when (this) {
        is FieldValue.Text -> value
        is FieldValue.Texts -> values.firstOrNull().orEmpty()
        else -> ""
    }

    private fun JsonElement.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** The day an ISO 8601 timestamp names — its first ten characters, whatever follows them. */
    private fun dayOf(timestamp: String): LocalDate? =
        runCatching { LocalDate.parse(timestamp.trim().take(10)) }.getOrNull()
}
