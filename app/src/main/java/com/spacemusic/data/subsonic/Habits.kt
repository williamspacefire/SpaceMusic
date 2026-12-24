package com.spacemusic.data.subsonic

import com.spacemusic.data.stats.ListenLog
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

/** The parts a day of listening falls into. A day is over at five in the morning, not at midnight. */
enum class DayPart {
    MORNING, AFTERNOON, EVENING, LATE;

    companion object {
        fun of(hour: Int): DayPart = when (hour) {
            in 5..11 -> MORNING
            in 12..17 -> AFTERNOON
            in 18..23 -> EVENING
            else -> LATE
        }
    }
}

/** Which part of which day it is. The small hours belong to the evening before them. */
data class Moment(val day: LocalDate, val part: DayPart) {
    companion object {
        fun at(millis: Long, zone: ZoneId): Moment {
            val time = Instant.ofEpochMilli(millis).atZone(zone)
            return Moment(time.minusHours(Habits.DAY_STARTS).toLocalDate(), DayPart.of(time.hour))
        }
    }
}

/**
 * What the listener plays when: the hours and the days of the week each of
 * their artists and genres belongs to, the tracks they keep skipping, and
 * the music they give the most of their attention.
 *
 * It is learnt from [listens] alone, by counting. Every listen speaks for the
 * hours around its own and the days like its own, the more so the more recent
 * it is, and an artist's share of the listening at a moment is held against
 * their share of all of it. Someone played as much on a Monday morning as
 * ever says nothing about Monday mornings. A few thousand listens are read in
 * milliseconds, so this runs on any phone, whenever it is asked.
 */
class Habits(listens: List<Listen>, private val now: Long, private val zone: ZoneId, acts: List<Act> = emptyList()) {

    /**
     * One track put on at [at]; [skipped] when it was not listened to.
     * [heard] is how much of it was, from 0 to 1, and [liking] what else was
     * done while it played, both null when only the play is known of.
     */
    data class Listen(
        val at: Long,
        val id: String,
        val artistId: String?,
        val genre: String?,
        val skipped: Boolean = false,
        val heard: Double? = null,
        val liking: Double? = null,
    )

    /** Something done to a track besides playing it, worth [liking], or a slight to it when that is negative. */
    data class Act(val at: Long, val id: String, val artistId: String?, val genre: String?, val liking: Double)

    private class Placed(val listen: Listen, val day: DayOfWeek, val hour: Double, val weight: Double)

    private val placed: List<Placed> = listens.map { listen ->
        val time = Instant.ofEpochMilli(listen.at).atZone(zone)
        Placed(
            listen,
            time.minusHours(DAY_STARTS).dayOfWeek,
            time.hour + time.minute / 60.0,
            fresh(listen.at),
        )
    }
    private val kept = placed.filterNot { it.listen.skipped }

    /** How the listening at some moment leans, away from what it is at any other. */
    inner class Leaning internal constructor(closeness: (DayOfWeek, Double) -> Double) {

        private val near = kept.map { it to it.weight * closeness(it.day, it.hour) }
        private val total = kept.sumOf { it.weight }
        private val here = near.sumOf { it.second }
        private val artists = lifts { it.artistId }
        private val genres = lifts { it.genre }
        private val direct: Map<String, Double> = near.groupBy({ it.first.listen.id }, { it.second }).mapValues { it.value.sum() }

        /** Whether enough was played at such a moment to say anything of it. */
        val known: Boolean = near.count { (listen, weight) -> weight >= CLOSE * listen.weight } >= LEAST

        /** How much more than usual these are played at this moment: 1 for as much, and for anyone not met yet. */
        fun of(artistId: String?, genre: String?): Double {
            if (!known) return 1.0
            val artist = artists[artistId]
            val kind = genres[genre]
            val lift = if (artist != null && kind != null) sqrt(artist * kind) else artist ?: kind ?: 1.0
            return lift.coerceIn(LOWEST, HIGHEST)
        }

        /** The same for one track, which being played at this very moment before speaks for. */
        fun of(id: String, artistId: String?, genre: String?): Double =
            if (!known) 1.0 else of(artistId, genre) * (1.0 + (direct[id] ?: 0.0))

        private fun lifts(by: (Listen) -> String?): Map<String?, Double> = near
            .filter { by(it.first.listen) != null }
            .groupBy { by(it.first.listen) }
            .mapValues { (_, theirs) ->
                val usual = theirs.sumOf { it.first.weight } / total
                // As if a handful more had been played here in the usual shares:
                // a single play at an odd hour is not a habit.
                (theirs.sumOf { it.second } + PRIOR * usual) / (here + PRIOR) / usual
            }
    }

    /** The leaning around [millis]: the hours near it, on that day of the week before the others. */
    fun around(millis: Long): Leaning {
        val time = Instant.ofEpochMilli(millis).atZone(zone)
        val today = time.minusHours(DAY_STARTS).dayOfWeek
        val hour = time.hour + time.minute / 60.0
        return Leaning { day, at -> sameHours(hour, at) * alike(today, day) }
    }

    /** The leaning of the weekend, which begins on Friday evening. */
    fun weekend(): Leaning = Leaning { day, hour ->
        when {
            day in WEEKEND -> 1.0
            day == DayOfWeek.FRIDAY && (hour >= FRIDAY_NIGHT || hour < DAY_STARTS) -> 1.0
            else -> 0.0
        }
    }

    /** A track left in its first seconds was turned down; one left halfway had been let play for a while. */
    private val skips: Map<String, Double> = HashMap<String, Double>().apply {
        for (skip in placed) if (skip.listen.skipped) {
            merge(skip.listen.id, skip.weight * (1.0 - (skip.listen.heard ?: 0.0)).coerceIn(LATE_SKIP, 1.0), Double::plus)
        }
        for (act in acts) if (act.liking < 0) merge(act.id, fresh(act.at) * -act.liking, Double::plus)
    }
    private val plays: Map<String, Double> = kept.groupBy { it.listen.id }.mapValues { rows -> rows.value.sumOf { it.weight } }

    /**
     * 1 for a track that is heard out, and less the more of its last outings
     * ended in a skip — against [count], how often it was ever played, here or
     * anywhere the server heard of. Skipping an old favourite says it was not
     * the moment for it, and hardly costs it anything; skipping a track on its
     * first outing says it did not please.
     */
    fun patience(id: String, count: Long): Double =
        1.0 / (1.0 + SKIP * (skips[id] ?: 0.0) / (1.0 + maxOf(plays[id] ?: 0.0, count.toDouble())))

    /** Whether [id], heard [count] times ever, was turned down when it was offered as something new. */
    fun turnedDown(id: String, count: Long): Boolean = patience(id, count) < TURNED_DOWN

    // What was done with the music, beyond letting it play. Only what this
    // device saw counts, on both sides: a play from elsewhere says nothing of it.
    private class Told(val id: String, val artistId: String?, val genre: String?, val liking: Double, val listens: Double)

    private val told: List<Told> =
        placed.mapNotNull { row -> row.listen.run { liking?.let { Told(id, artistId, genre, it * row.weight, row.weight) } } } +
            acts.filter { it.liking > 0 }.map { Told(it.id, it.artistId, it.genre, it.liking * fresh(it.at), 0.0) }
    private val usual = told.sumOf { it.liking } / told.sumOf { it.listens }.coerceAtLeast(1.0)
    private val likingOf = told.groupBy { it.id }.mapValues { rows -> rows.value.sumOf { it.liking } }
    private val artistLiking = told.filter { it.artistId != null }.groupBy { it.artistId }.mapValues { beyondUsual(it.value) }
    private val genreLiking = told.filter { it.genre != null }.groupBy { it.genre }.mapValues { beyondUsual(it.value) }

    private fun beyondUsual(rows: List<Told>): Double =
        ((rows.sumOf { it.liking } + FEW * usual) / (rows.sumOf { it.listens } + FEW) - usual).coerceAtLeast(0.0)

    /**
     * How much more than others the listener makes of this music: from 1 for
     * nothing in particular to [FONDEST]. The track itself says the most, and
     * then its artist and its kind, so that reading along to some songs of a
     * kind speaks for the others. Held against what the listener does with all
     * their music, or someone who always has the lyrics up would seem to love
     * everything. It only ever adds: music for driving is not looked at, and
     * is none the worse for it.
     */
    fun fondness(id: String, artistId: String?, genre: String?): Double {
        val own = likingOf[id] ?: 0.0
        val more = OWN * own / (1.0 + own) + ARTIST * (artistLiking[artistId] ?: 0.0) + GENRE * (genreLiking[genre] ?: 0.0)
        return (1.0 + more).coerceAtMost(FONDEST)
    }

    private fun fresh(at: Long): Double = maxOf(0.5.pow((now - at).coerceAtLeast(0L) / Taste.DAY_MS / HALF_LIFE_DAYS), OLD)

    private fun sameHours(a: Double, b: Double): Double {
        val apart = abs(a - b).let { minOf(it, 24.0 - it) }
        return exp(-apart * apart / (2 * HOURS * HOURS))
    }

    private fun alike(a: DayOfWeek, b: DayOfWeek): Double = when {
        a == b -> 1.0
        (a in WEEKEND) == (b in WEEKEND) -> SAME_KIND
        else -> OTHER_KIND
    }

    companion object {
        /** The hour a new day of listening begins at. */
        const val DAY_STARTS = 5L

        val WEEKEND = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
        const val FRIDAY_NIGHT = 18.0

        /** Three weeks: a new habit is told from an old one within a month. */
        private const val HALF_LIFE_DAYS = 21.0

        /** What is left of a listen however old: a habit of last winter is still a hint. */
        private const val OLD = 0.05

        /** How many hours either side a listen speaks for. */
        private const val HOURS = 1.75
        private const val SAME_KIND = 0.6
        private const val OTHER_KIND = 0.2

        private const val PRIOR = 3.0
        private const val CLOSE = 0.3
        private const val LEAST = 12
        private const val LOWEST = 0.3
        private const val HIGHEST = 3.5
        private const val SKIP = 1.0

        /** What is left of a skip when half of the track had been heard, or more. */
        private const val LATE_SKIP = 0.5

        /** The listens' worth of the usual an artist or a kind is taken to have to begin with. */
        private const val FEW = 4.0
        private const val OWN = 0.5
        private const val ARTIST = 0.5
        private const val GENRE = 0.35
        private const val FONDEST = 1.8

        /**
         * What a listen says beyond that it happened, from the parts of it
         * the player was [watched] and the lyrics [read], how often it was
         * gone back in, and whether it was turned up.
         */
        fun likingOf(watched: Double, read: Double, again: Int, louder: Boolean): Double =
            0.2 * watched.coerceIn(0.0, 1.0) + 0.6 * read.coerceIn(0.0, 1.0) + 0.3 * again.coerceAtMost(3) + if (louder) 0.3 else 0.0

        fun likingOf(sign: ListenLog.Sign): Double = when (sign) {
            ListenLog.Sign.CHOSEN -> 0.3
            ListenLog.Sign.EXPLORED -> 0.4
            ListenLog.Sign.QUEUED -> 0.5
            ListenLog.Sign.DOWNLOADED -> 0.8
            ListenLog.Sign.PLAYLIST, ListenLog.Sign.SHARED -> 1.2
            ListenLog.Sign.REMOVED -> -0.4
        }

        /** Below what one skip some days ago leaves of a track never heard, and above what it leaves of one heard twice. */
        private const val TURNED_DOWN = 0.7
    }
}
