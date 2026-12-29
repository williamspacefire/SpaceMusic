package com.spacemusic.data.subsonic

import com.spacemusic.data.settings.AiPlace
import com.spacemusic.data.settings.AppSettings
import android.content.Context
import com.spacemusic.data.TrackLog
import com.spacemusic.data.stats.ListenLog
import com.spacemusic.data.stats.ListeningStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import kotlin.random.Random

/**
 * The playlists that make themselves: one for the moment, which changes with
 * the part of the day and the day of the week, one for the weekend, and what
 * was listened to this week, this month and at this time last year.
 *
 * The listener's own tracks in them are chosen on this device from what they
 * play when — see [Habits]. AudioMuse only adds what sounds like those, off
 * the neighbours [Suggestions] keeps, so without it they are made all the
 * same. Each is kept as it was made, for a page to open and play what its
 * card showed.
 */
object AutoPlaylists {

    private const val TAG = "AutoPlaylists"

    enum class Kind { MOMENT, WEEKEND, WEEK, MONTH, LAST_YEAR }

    /**
     * One of them. [day] is the one it was made for, as an epoch day: the
     * weekend's is its Saturday. [month] is what [Kind.MONTH] is about. [seeds]
     * are the tracks AudioMuse was to be asked around, and [widened] whether
     * it had been.
     */
    @Serializable
    data class Made(
        val server: String,
        val kind: Kind,
        val day: Long,
        val part: DayPart? = null,
        val month: String? = null,
        val ids: List<String> = emptyList(),
        val seeds: List<String> = emptyList(),
        val widened: Boolean = false,
        /** Which of the listener's AIs had a say in it; see [Reading.voices]. */
        val voices: Int = 0,
        /** The tracks they brought in; null in one made before that was written down. */
        val chosen: List<String>? = null,
    ) {
        /** What names it in a mix's spec. */
        val spec: String get() = "auto:$day:$kind" + (part?.let { ".$it" } ?: "")
    }

    private var file: File? = null
    private val json = Json { ignoreUnknownKeys = true }
    private val making = Mutex()

    @Volatile private var kept: List<Made> = emptyList()

    fun init(context: Context) = open(File(context.filesDir, "subsonic-library"))

    internal fun open(directory: File) {
        val at = File(directory.apply { mkdirs() }, "auto-playlists.json")
        file = at
        kept = runCatching { json.decodeFromString(ListSerializer(Made.serializer()), at.readText()) }.getOrDefault(emptyList())
    }

    /** The tracks of the one a spec names; a page left open overnight still has its own. */
    fun idsOf(server: String, spec: String): List<String> = of(server, spec)?.ids.orEmpty()

    /** Those of [idsOf] an AI brought in. */
    fun chosenOf(server: String, spec: String): Set<String> = of(server, spec)?.chosen.orEmpty().toSet()

    private fun of(server: String, spec: String): Made? = kept.firstOrNull { it.server == server && it.spec == spec }

    /** What [library]'s listener plays when, as far as this device and the server know. */
    fun habits(library: List<SubsonicSong>, server: String, now: Long, zone: ZoneId = ZoneId.systemDefault()): Habits {
        val byId = library.associateBy { it.id }
        val logged = mutableListOf<Habits.Listen>()
        val acts = mutableListOf<Habits.Act>()
        for (row in ListenLog.rows()) {
            val (from, id) = SubsonicSongs.parsePackedId(row.id) ?: continue
            val song = byId[id]?.takeIf { from == server } ?: continue
            row.sign?.let { sign -> acts += Habits.Act(row.at, id, song.artistId, genreOf(song), Habits.likingOf(sign)) }
            if (row.sign != null) continue
            val ms = row.ms.toDouble()
            logged += Habits.Listen(
                row.at, id, song.artistId, genreOf(song), row.skipped,
                heard = if (row.length > 0L) (ms / row.length).coerceIn(0.0, 1.0) else null,
                liking = if (row.ms > 0L) Habits.likingOf(row.watched / ms, row.read / ms, row.again, row.louder) else null,
            )
        }
        // The server remembers one time for each track, its last play: little
        // of each, and a great deal of all of them, from before this device
        // wrote anything down and from every other app.
        val times = logged.groupBy({ it.id }, { it.at })
        val served = library.mapNotNull { song ->
            val at = ServerPlays.lastPlayOf(song)
            if (at <= 0L || times[song.id].orEmpty().any { kotlin.math.abs(it - at) <= SAME_MS }) return@mapNotNull null
            Habits.Listen(at, song.id, song.artistId, genreOf(song))
        }
        return Habits(logged + served, now, zone, acts)
    }

    fun genreOf(song: SubsonicSong): String? = song.genre?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    /**
     * The playlists for [now], each as already made or made anew when its
     * time has come, or when AudioMuse has since named what is around its
     * tracks. One with too little to go on is left out.
     */
    suspend fun current(
        server: String,
        library: List<SubsonicSong>,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<Made> = making.withLock {
        withContext(Dispatchers.Default) {
            val began = System.nanoTime()
            val moment = Moment.at(now, zone)
            val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            val byId = library.associateBy { it.id }
            val habits by lazy(LazyThreadSafetyMode.NONE) { habits(library, server, now, zone) }
            val heard by lazy(LazyThreadSafetyMode.NONE) { Suggestions.heardOf(library) }

            val ai = AppSettings.aiIn(AiPlace.MOMENT)
            val made = mutableListOf<Made>()
            suspend fun offer(empty: Made, make: suspend (Made) -> Made?) {
                val last = kept.firstOrNull { it.server == server && it.spec == empty.spec }
                val stands = last != null && (last.widened || last.seeds.none { Suggestions.around(it).isNotEmpty() }) &&
                    (last.seeds.isEmpty() || (if (ai) Reading.voices(server) and last.voices.inv() else last.voices) == 0) &&
                    (last.voices == 0 || last.chosen != null)
                (if (stands) last else make(empty) ?: last)?.let(made::add)
            }

            offer(Made(server, Kind.MOMENT, moment.day.toEpochDay(), moment.part)) { empty ->
                mixed(empty, habits.around(now), habits, heard, byId, now)
            }
            weekendOf(moment)?.let { saturday ->
                offer(Made(server, Kind.WEEKEND, saturday.toEpochDay())) { empty ->
                    mixed(empty, habits.weekend(), habits, heard, byId, now)
                }
            }
            offer(Made(server, Kind.WEEK, today.toEpochDay())) { empty ->
                heardBetween(empty, today.minusDays(6), today, byId, zone)
            }
            // Until the new month has something to show, it is the last one's.
            val month = YearMonth.from(today).let { if (today.dayOfMonth < MONTH_FROM) it.minusMonths(1) else it }
            offer(Made(server, Kind.MONTH, today.toEpochDay(), month = month.toString())) { empty ->
                heardBetween(empty, month.atDay(1), month.atEndOfMonth(), byId, zone)
            }
            val lastYear = today.minusYears(1)
            offer(Made(server, Kind.LAST_YEAR, today.toEpochDay())) { empty ->
                heardBetween(empty, lastYear.minusDays(LAST_YEAR_AROUND), lastYear.plusDays(LAST_YEAR_AROUND), byId, zone)
            }

            val next = (made + kept.filterNot { old -> made.any { it.server == old.server && it.spec == old.spec } })
                .filter { it.day > today.toEpochDay() - DAYS_KEPT }
            if (next != kept) {
                kept = next
                write(next)
                TrackLog.d(TAG, "for ${moment.day.dayOfWeek} ${moment.part}: " + made.joinToString { "${it.kind}=${it.ids.size}" } + " in ${(System.nanoTime() - began) / 1_000_000} ms")
            }
            made
        }
    }

    /** The Saturday of the weekend [moment] is in, which starts on Friday evening. */
    private fun weekendOf(moment: Moment): LocalDate? = when (moment.day.dayOfWeek) {
        DayOfWeek.FRIDAY -> moment.day.plusDays(1).takeIf { moment.part == DayPart.EVENING || moment.part == DayPart.LATE }
        DayOfWeek.SATURDAY, DayOfWeek.SUNDAY -> moment.day.with(TemporalAdjusters.previousOrSame(DayOfWeek.SATURDAY))
        else -> null
    }

    /** What [leaning] favours of the listener's own, and what those lead to that they have not played. */
    private fun mixed(
        empty: Made,
        leaning: Habits.Leaning,
        habits: Habits,
        heard: List<Taste.Heard>,
        byId: Map<String, SubsonicSong>,
        now: Long,
    ): Made? {
        if (!leaning.known) return null
        fun artistOf(id: String): String? = byId[id]?.artistId
        val leans = heard.mapNotNull { track ->
            val song = byId[track.id]?.takeIf(Suggestions::isASong) ?: return@mapNotNull null
            track to leaning.of(track.id, track.artistId, genreOf(song))
        }
        // What belongs to other hours stays out, however much it is played at
        // them, unless next to nothing would be left.
        val fits = leans.filter { it.second >= FITS }.takeIf { it.size >= FITTING }.let { it ?: leans }
            .map { (track, lean) ->
                val liked = habits.patience(track.id, track.count) * habits.fondness(track.id, track.artistId, byId[track.id]?.let(::genreOf))
                track.id to Taste.weight(track, now) * lean * lean * liked
            }
            .sortedByDescending { it.second }
            .map { it.first }
            .take(POOL)
        val random = Random(empty.spec.hashCode())
        val family = empty.kind.name
        // The same evening a week ago played something else.
        val served = kept
            .filter { it.server == empty.server && it.kind == empty.kind && it.spec != empty.spec }
            .map { MixRotation.Served(it.spec, family, it.day, it.ids) }
        val own = Taste.capped(
            MixRotation.order(fits, MixRotation.lastServed(served, family), emptySet(), empty.day, random),
            PER_ARTIST,
            ::artistOf,
        )
        if (own.size < LEAST) return null
        val seeds = Taste.capped(fits.take(SEEDS_AMONG).shuffled(random), 1, ::artistOf).take(SEEDS)
        val around = seeds.associateWith { Suggestions.around(it) }
        val known = heard.mapTo(HashSet()) { it.id }
        fun isNew(id: String) = id !in known && byId[id]?.let(Suggestions::isASong) == true && !habits.turnedDown(id, 0L)
        val named = Taste.votes(seeds, around).filter(::isNew)
        val ai = AppSettings.aiIn(AiPlace.MOMENT)
        val reading = if (ai) Reading.of(empty.server, heard, habits, byId) else null
        val ranked = when {
            reading == null -> named
            // Without AudioMuse, what reads alike stands in for what sounds alike.
            named.isEmpty() -> reading.nearest(byId.keys.filter(::isNew), POOL)
            else -> reading.reorder(named)
        }
        val raised = reading?.raised(named, ranked).orEmpty()
        val new = Taste.capped(ranked, NEW_PER_ARTIST, ::artistOf)
        // Two of theirs for each new one: this is for putting on, not for exploring.
        val ids = own.chunked(2).withIndex().flatMap { (at, pair) -> pair + listOfNotNull(new.getOrNull(at)) }.take(TRACKS)
        return empty.copy(
            ids = ids,
            seeds = seeds,
            widened = around.values.any { it.isNotEmpty() },
            voices = if (ai) Reading.voices(empty.server) else 0,
            chosen = ids.filter { it in raised },
        )
    }

    /**
     * What was played from [from] to [to], the most played first.
     *
     * Most of it only the server heard, which tells when a track was last
     * played and not how often in those days, so most of it is level. The
     * week then puts the latest first, and the longer stretches what has been
     * played most over the years: by the same rule the month would open with
     * the very tracks of the week.
     */
    private suspend fun heardBetween(
        empty: Made,
        from: LocalDate,
        to: LocalDate,
        byId: Map<String, SubsonicSong>,
        zone: ZoneId,
    ): Made? {
        val plays = HashMap<String, Int>()
        ListeningStats.playsBetween(from, to).forEach { (packed, count) ->
            val (server, id) = SubsonicSongs.parsePackedId(packed) ?: return@forEach
            if (server == empty.server) plays.merge(id, count, Int::plus)
        }
        // And what only the server heard of: played in another app, once at least.
        val start = from.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val last = byId.values.associate { it.id to ServerPlays.lastPlayOf(it) }
        last.forEach { (id, at) -> if (at in start until end) plays.putIfAbsent(id, 1) }
        val ranked = plays.keys
            .filter { id -> byId[id]?.let(Suggestions::isASong) == true }
            .sortedWith(
                compareByDescending<String> { plays.getValue(it) }
                    .thenByDescending { if (empty.kind == Kind.WEEK) 0L else ServerPlays.countOf(byId.getValue(it)) }
                    .thenByDescending { last[it] ?: 0L }
                    .thenBy { it },
            )
        // An album heard through once is not half of the month.
        val ids = Taste.capped(ranked, PER_ARTIST_HEARD) { byId[it]?.artistId }.take(TRACKS)
        return empty.copy(ids = ids, widened = true).takeIf { ids.size >= LEAST }
    }

    private suspend fun write(rows: List<Made>) = withContext(Dispatchers.IO) {
        runCatching {
            file?.let { target ->
                val part = File(target.path + ".part")
                part.writeText(json.encodeToString(ListSerializer(Made.serializer()), rows))
                part.renameTo(target)
            }
        }.onFailure { TrackLog.w(TAG, "playlists not written: ${it.message}") }
        Unit
    }

    private const val SAME_MS = 10 * 60 * 1000L
    private const val DAYS_KEPT = MixRotation.REST_DAYS
    private const val TRACKS = 40
    private const val LEAST = 8
    private const val POOL = 150
    private const val FITS = 0.9
    private const val FITTING = 20
    private const val PER_ARTIST = 3
    private const val PER_ARTIST_HEARD = 4
    private const val NEW_PER_ARTIST = 2
    private const val SEEDS = 8
    private const val SEEDS_AMONG = 40
    private const val MONTH_FROM = 8
    private const val LAST_YEAR_AROUND = 15L
}
