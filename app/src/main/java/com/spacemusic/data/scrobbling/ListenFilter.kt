package com.spacemusic.data.scrobbling

import com.spacemusic.data.sources.TrackMatcher
import com.spacemusic.data.stats.StoredBucket
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * Tells the listens of a scrobbling account that are already counted from the
 * ones made in other apps.
 *
 * Two kinds of evidence, the better one first:
 *
 *  - **Times.** Since [since] every play made here has a row in [PlayLedger],
 *    and a listen of the same song at the same time is that play.
 *  - **Days.** Before that, and for plays made on the listener's other devices,
 *    all there is is how often a song was played on a given day. Three listens
 *    on the account and two on record leave one that came from elsewhere, so
 *    each listen uses up one of the day's plays until there are none.
 *
 * Listens have to be offered oldest first, and a day whole, or the counting is
 * off. Offering the same ones again finds nothing new.
 *
 * [own] and [peers] read a month of the listening record: this device's, and
 * its other devices' copies. Each is read once, before anything is added to it.
 */
internal class ListenFilter(
    private val service: String,
    rows: List<PlayLedger.Row>,
    private val since: Long,
    private val zone: ZoneId,
    private val own: (YearMonth) -> StoredBucket?,
    private val peers: (YearMonth) -> List<StoredBucket>,
) {
    enum class Verdict {
        /** Dealt with by an earlier import. */
        DONE,

        /** Counted already: played in this app, here or on another device. */
        COUNTED,

        /** From somewhere else, and not on record yet. */
        NEW,
    }

    private class Played(val title: String, val artist: String, val id: String, var left: Int)

    private class Month(
        val ownDays: Map<String, List<Played>>,
        /** Plays of a month filed before days were kept: all that is known is the month. */
        val ownLoose: List<Played>,
        val peerDays: Map<String, List<Played>>,
        val peerLoose: List<Played>,
    )

    private val mine = rows.filter { it.from != service }.groupBy { titleKey(it.title) }
    private val handled = rows.filter { it.from == service }.groupBy { it.at }
    private val months = HashMap<YearMonth, Month>()
    private var last: ScrobbleHistoryImporter.Listen? = null

    /** What [listen] is; [id] is the library's own row for it, when it has one. */
    fun judge(listen: ScrobbleHistoryImporter.Listen, id: String?): Verdict {
        val at = listen.playedAtMillis
        // The same play sent twice, by a server and an app that both scrobble.
        val twice = last?.let { at - it.playedAtMillis in 0..TWICE_MS && sameSong(it.title, it.artist, listen) } == true
        last = listen
        val done = handled[at]?.firstOrNull { titleKey(it.title) == titleKey(listen.title) }
        if (done != null) {
            // It used up a play of its day then, and has to again: what is left
            // of the day is what the listens after it are measured against.
            // One that was brought in is on this device's own record by now.
            claim(listen, id, peersToo = done.claimed)
            return Verdict.DONE
        }
        val timed = mine[titleKey(listen.title)].orEmpty().any {
            at in (it.start - NEAR_MS)..(it.at + NEAR_MS) && TrackMatcher.sharesArtist(it.artist, listen.artist)
        }
        return if (twice || timed || claim(listen, id)) Verdict.COUNTED else Verdict.NEW
    }

    private fun claim(listen: ScrobbleHistoryImporter.Listen, id: String?, peersToo: Boolean = true): Boolean {
        val at = listen.playedAtMillis
        val day = dayOf(at)
        // A play is filed when enough of it was heard, so one started just
        // before midnight stands under the next day.
        return listOf(day, dayOf(at + FILED_WITHIN_MS)).distinct().any { date ->
            val month = month(YearMonth.from(date))
            val key = date.toString()
            (at < since && take(month.ownDays[key].orEmpty(), listen, id)) ||
                (peersToo && take(month.peerDays[key].orEmpty(), listen, id))
        } || month(YearMonth.from(day)).let { month ->
            (at < since && take(month.ownLoose, listen, id)) ||
                (peersToo && take(month.peerLoose, listen, id))
        }
    }

    private fun take(plays: List<Played>, listen: ScrobbleHistoryImporter.Listen, id: String?): Boolean {
        val found = plays.firstOrNull { it.left > 0 && (it.id == id || sameSong(it.title, it.artist, listen)) } ?: return false
        found.left--
        return true
    }

    private fun sameSong(title: String, artist: String, listen: ScrobbleHistoryImporter.Listen): Boolean =
        titleKey(title) == titleKey(listen.title) && TrackMatcher.sharesArtist(artist, listen.artist)

    private fun dayOf(at: Long): LocalDate = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()

    private fun month(month: YearMonth): Month = months.getOrPut(month) {
        val mine = listOfNotNull(own(month))
        val theirs = peers(month)
        Month(daysOf(mine), looseOf(mine), daysOf(theirs), looseOf(theirs))
    }

    private fun daysOf(buckets: List<StoredBucket>): Map<String, List<Played>> {
        val days = HashMap<String, MutableList<Played>>()
        for (track in buckets.flatMap { it.tracks }) for ((day, stats) in track.days) {
            // Heard but not for long enough to be a play: the account was
            // still told of it.
            val count = maxOf(stats.plays, if (stats.ms > 0) 1 else 0)
            if (count > 0) days.getOrPut(day) { mutableListOf() } += Played(track.title, track.artist, track.id, count)
        }
        return days
    }

    private fun looseOf(buckets: List<StoredBucket>): List<Played> = buckets.flatMap { it.tracks }
        .filter { it.days.isEmpty() && it.plays > 0 }
        .map { Played(it.title, it.artist, it.id, it.plays) }

    companion object {
        /** How far a service's time for a play may be from this app's own. */
        private const val NEAR_MS = 10 * 60 * 1000L
        private const val TWICE_MS = 30_000L
        private const val FILED_WITHIN_MS = 5 * 60 * 1000L

        private val FEATURED = Regex("""\s*[(\[]\s*(feat|ft|featuring|with)\b[^)\]]*[)\]]|\s+(feat|ft)\.?\s.*$""")
        private val MARKS = Regex("""\p{Mn}+""")
        private val PUNCTUATION = Regex("""[^\p{L}\p{N}]+""")

        /**
         * A title as two spellings of it have in common: no case, accents or
         * punctuation, and no guests, which one side names and the other
         * credits. "Live" and "Remix" stay: those are other recordings.
         */
        fun titleKey(title: String): String {
            val plain = Normalizer.normalize(title.lowercase(), Normalizer.Form.NFD).replace(MARKS, "")
            return plain.replace(FEATURED, "").replace(PUNCTUATION, " ").trim().ifEmpty { plain.trim() }
        }
    }
}
