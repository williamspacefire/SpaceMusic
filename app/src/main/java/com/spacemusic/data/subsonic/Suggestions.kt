package com.spacemusic.data.subsonic

import android.content.Context
import com.spacemusic.data.TrackLog
import com.spacemusic.data.audiomuse.AudioMuseClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDate
import kotlin.random.Random

/**
 * What Home suggests from AudioMuse, worked out from the listening rather
 * than from a phrase: the day's mixes, one for each kind of music the
 * listener has going; what sits near a track they played lately; and what
 * they have never played that much of what they love leads to.
 *
 * Working it out takes AudioMuse some seconds, so the result is kept: the
 * page opens on the last one, and the next replaces it in place. Ids only —
 * a row is read from the library when it is drawn or played, which is also
 * what lets all of it play with AudioMuse away.
 */
object Suggestions {

    private const val TAG = "Suggestions"

    /** One of the day's mixes. [artists] are the ones it is billed under. */
    @Serializable
    data class Mix(val index: Int, val ids: List<String>, val artists: List<String>)

    /** What [seed], a track played lately, leads to. */
    @Serializable
    data class Because(val seed: String, val ids: List<String>)

    @Serializable
    data class Set(
        val server: String,
        val day: Long,
        val at: Long,
        val mixes: List<Mix> = emptyList(),
        val because: List<Because> = emptyList(),
        val unheard: List<String> = emptyList(),
    )

    /** AudioMuse's neighbours of one track. They follow from the files, so they keep. */
    @Serializable
    private data class Near(val id: String, val day: Long, val ids: List<String>)

    private var folder: File? = null
    private val json = Json { ignoreUnknownKeys = true }
    private val building = Mutex()

    @Volatile private var kept: List<Set> = emptyList()
    @Volatile private var near: Map<String, Near> = emptyMap()

    fun init(context: Context) = open(File(context.filesDir, "subsonic-library"))

    internal fun open(directory: File) {
        folder = directory.apply { mkdirs() }
        kept = read(SETS, Set.serializer())
        near = read(NEAR, Near.serializer()).associateBy { it.id }
    }

    /** The last set worked out for [server], whatever its day. */
    fun latest(server: String): Set? = kept.firstOrNull { it.server == server }

    /** The tracks of one day's mix; a page left open overnight still has its own. */
    fun mixOf(server: String, day: Long, index: Int): List<String> =
        kept.firstOrNull { it.server == server && it.day == day }?.mixes?.firstOrNull { it.index == index }?.ids.orEmpty()

    /**
     * The set for now, worked out when what is kept has grown old or [renew]
     * asks for another reading. The day's mixes stay the day's; the rest
     * follows the listening through it. Null when there is nothing to go on —
     * no history, or no answer from AudioMuse and nothing kept.
     *
     * [library] is the synced songs, and [recent] the ids played last.
     */
    suspend fun current(
        muse: AudioMuseClient,
        server: String,
        library: List<SubsonicSong>,
        recent: List<String>,
        renew: Boolean,
        now: Long = System.currentTimeMillis(),
        today: Long = LocalDate.now().toEpochDay(),
    ): Set? = building.withLock {
        val last = latest(server)
        val sameDay = last?.day == today
        if (last != null && sameDay && !renew && now - last.at < MAX_AGE_MS) return@withLock last
        withContext(Dispatchers.Default) {
            val built = build(muse, server, library, recent, last.takeIf { sameDay }, now, today) ?: return@withContext last
            kept = (listOf(built) + kept.filterNot { it.server == server && it.day == today })
                .filter { it.day > today - DAYS_KEPT }
            write(SETS, kept, Set.serializer())
            built
        }
    }

    private suspend fun build(
        muse: AudioMuseClient,
        server: String,
        library: List<SubsonicSong>,
        recent: List<String>,
        soFar: Set?,
        now: Long,
        today: Long,
    ): Set? {
        val started = System.nanoTime()
        val byId = library.associateBy { it.id }
        val heard = heardOf(library)
        if (heard.isEmpty()) return null
        val known = heard.mapTo(HashSet()) { it.id }
        val dayRandom = Random(today * 31 + server.hashCode())
        val random = Random(now)
        val seeds = Taste.seeds(heard, now, dayRandom, SEEDS)
        // What was played last says where the ear is now. One a kind: an
        // album heard through is one reason, not twelve.
        val leads = Taste.capped(recent.mapNotNull(byId::get).filter(::isASong), 1) { it.artistId }
            .take(BECAUSE_FROM)
            .shuffled(random)
            .take(BECAUSE_ASKED)
        neighbours(muse, seeds.map { it.id } + leads.map { it.id }, today)
        val around = (seeds.map { it.id } + leads.map { it.id }).distinct()
            .associateWith { id -> near[id]?.ids.orEmpty().filter { byId[it]?.let(::isASong) == true } }
        if (around.values.all { it.isEmpty() }) return null

        val served = kept.filter { it.server == server && it.day != today }
        fun artistOf(id: String): String? = byId[id]?.artistId
        fun once(ids: List<String>): List<String> = ids.distinctBy { id ->
            val row = byId.getValue(id)
            row.artistId.orEmpty() + "|" + row.title.substringBefore(" (").trim().lowercase()
        }

        val mixes = soFar?.mixes?.takeIf { it.isNotEmpty() } ?: run {
            val mixed = HashSet<String>()
            val history = served.flatMap { set -> set.mixes.map { MixRotation.Served("", MIXES, set.day, it.ids) } }
            Taste.groups(seeds, around, now, MIX_COUNT).mapIndexedNotNull { index, group ->
                val pool = once(group.map { it.id } + Taste.votes(group.map { it.id }, around)).filterNot { it in mixed }
                val order = MixRotation.order(pool, MixRotation.lastServed(history, MIXES), emptySet(), today, dayRandom)
                // Half of it the listener's own, half what their own leads to.
                val (own, new) = order.partition { it in known }
                val ids = Taste.capped(Taste.alternated(own, new), MIX_PER_ARTIST, ::artistOf).take(MIX_TRACKS)
                if (ids.size < MIX_LEAST) return@mapIndexedNotNull null
                mixed += ids
                Mix(index, ids, billing(group.map { it.id } + ids, byId))
            }
        }

        val because = leads.mapNotNull { lead ->
            val lately = recent.take(LATELY).toHashSet()
            val ids = Taste.capped(
                once(around[lead.id].orEmpty().filterNot { it in lately || it == lead.id }),
                BECAUSE_PER_ARTIST,
                ::artistOf,
            ).take(ROWS)
            Because(lead.id, ids).takeIf { ids.size >= ROWS_LEAST }
        }.take(BECAUSE_SHOWN)

        val candidates = once(Taste.votes(seeds.map { it.id }, around).filterNot { it in known }).take(UNHEARD_POOL)
        val shown = served.flatMap { set -> listOf(MixRotation.Served("", UNHEARD, set.day, set.unheard)) } +
            listOfNotNull(soFar?.let { MixRotation.Served("", UNHEARD, today, it.unheard.take(ROWS)) })
        val unheard = Taste.capped(
            MixRotation.order(candidates, MixRotation.lastServed(shown, UNHEARD), emptySet(), today, random),
            UNHEARD_PER_ARTIST,
            ::artistOf,
        ).take(MIX_TRACKS)

        TrackLog.d(
            TAG,
            "worked out from ${seeds.size} seeds in ${(System.nanoTime() - started) / 1_000_000} ms: " +
                "${mixes.size} mixes, ${because.size} because, ${unheard.size} unheard",
        )
        return Set(server, today, now, mixes, because, unheard)
    }

    /** The tracks the listener has played or starred, as [Taste] reads them. */
    fun heardOf(library: List<SubsonicSong>): List<Taste.Heard> = library.mapNotNull { row ->
        val count = ServerPlays.countOf(row)
        val starred = SubsonicLibraryCache.isTrackStarred(row.id)
        if (count <= 0L && !starred) return@mapNotNull null
        Taste.Heard(row.id, row.artistId, count, ServerPlays.lastPlayOf(row), starred)
    }

    /** Not an intro, a skit or an interlude: those sound like many things and are wanted for none. */
    fun isASong(row: SubsonicSong): Boolean = row.duration == 0 || row.duration >= SHORTEST_SEC

    /** The artists of [ids] by their share of them, the first few names. */
    private fun billing(ids: List<String>, byId: Map<String, SubsonicSong>): List<String> = ids
        .mapNotNull { id -> byId[id]?.artistId }
        .groupingBy { it }.eachCount().entries
        .sortedByDescending { it.value }
        .mapNotNull { SubsonicLibraryCache.artistById(it.key)?.name }
        .take(BILLED)

    /** Asks AudioMuse around each of [ids] it hasn't been asked around lately. */
    private suspend fun neighbours(muse: AudioMuseClient, ids: List<String>, today: Long) {
        val asked = ids.distinct().filter { id -> near[id]?.let { today - it.day < NEAR_DAYS } != true }
        if (asked.isEmpty()) return
        // A few at a time: AudioMuse is a home server with other work to do.
        val gate = Semaphore(NEAR_AT_ONCE)
        val answers = coroutineScope {
            asked.map { id ->
                async {
                    gate.withPermit {
                        runCatching { muse.similarTracks(id, NEAR_TRACKS).map { it.itemId } }
                            .onFailure { TrackLog.d(TAG, "nothing around $id: ${it.message}") }
                            .getOrNull()
                            ?.let { Near(id, today, it) }
                    }
                }
            }.awaitAll().filterNotNull()
        }
        if (answers.isEmpty()) return
        near = (near + answers.associateBy { it.id }).values
            .sortedByDescending { it.day }
            .take(NEAR_KEPT)
            .associateBy { it.id }
        write(NEAR, near.values.toList(), Near.serializer())
    }

    private fun <T> read(name: String, serializer: KSerializer<T>): List<T> = runCatching {
        json.decodeFromString(ListSerializer(serializer), File(folder, name).readText())
    }.getOrDefault(emptyList())

    private suspend fun <T> write(name: String, rows: List<T>, serializer: KSerializer<T>) = withContext(Dispatchers.IO) {
        runCatching {
            val part = File(folder, "$name.part")
            part.writeText(json.encodeToString(ListSerializer(serializer), rows))
            part.renameTo(File(folder, name))
        }.onFailure { TrackLog.w(TAG, "$name not written: ${it.message}") }
        Unit
    }

    private const val SETS = "suggestions.json"
    private const val NEAR = "neighbours.json"
    private const val MIXES = "mixes"
    private const val UNHEARD = "unheard"

    private const val MAX_AGE_MS = 6 * 60 * 60 * 1000L
    private const val DAYS_KEPT = MixRotation.REST_DAYS
    private const val SEEDS = 28
    private const val NEAR_TRACKS = 100
    private const val NEAR_DAYS = 14L
    private const val NEAR_KEPT = 300
    private const val NEAR_AT_ONCE = 3

    private const val MIX_COUNT = 5
    private const val MIX_TRACKS = 40
    private const val MIX_LEAST = 12
    private const val MIX_PER_ARTIST = 4
    private const val BILLED = 4

    private const val ROWS = 12
    private const val ROWS_LEAST = 6
    private const val LATELY = 25
    private const val BECAUSE_FROM = 8
    private const val BECAUSE_ASKED = 3
    private const val BECAUSE_SHOWN = 2
    private const val BECAUSE_PER_ARTIST = 2
    private const val UNHEARD_POOL = 300
    private const val UNHEARD_PER_ARTIST = 2
    private const val SHORTEST_SEC = 75
}
