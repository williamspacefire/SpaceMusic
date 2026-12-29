package com.spacemusic.data.albums

import android.content.Context
import com.spacemusic.data.TrackLog
import com.spacemusic.data.albums.MusicBrainz.plain
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicSong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.YearMonth

/**
 * What the library's artists put out and are about to, month by month, from
 * MusicBrainz.
 *
 * Asked for half a year at a time, dozens of artists to a question: at one
 * question a second a whole library is some ten seconds, and turning a page
 * of the calendar mostly none. What was found is kept, and is what shows with
 * no network.
 */
object ReleaseCalendar {

    enum class Kind { ALBUM, EP, SINGLE, OTHER }

    enum class Status { IN_LIBRARY, MISSING, UPCOMING }

    /** One release. [artistIds] are the library's own, of those credited on it. */
    @Serializable
    data class Release(
        val id: String,
        val title: String,
        val artist: String,
        val artistIds: List<String>,
        /** "2027-03-05", or "2027-03" while only the month is known. */
        val date: String,
        val kind: Kind,
    ) {
        val month: YearMonth get() = YearMonth.parse(date.take(7))
        val day: LocalDate? get() = date.takeIf { it.length >= 10 }?.let(LocalDate::parse)
        val coverUrl: String get() = "https://coverartarchive.org/release-group/$id/front-250"
    }

    /** An artist of the library, and some albums to know them by. */
    internal data class Followed(val id: String, val name: String, val titles: List<String>)

    @Serializable
    internal data class Half(val at: Long = 0L, val who: Int = 0, val releases: List<Release> = emptyList())

    @Serializable
    internal data class Stored(
        /** The library's artists by name, as MusicBrainz numbers them. */
        val artists: Map<String, String> = emptyMap(),
        /** By the half's first month. */
        val halves: Map<String, Half> = emptyMap(),
    )

    sealed interface State {
        data object Idle : State
        data class Looking(val done: Int, val total: Int) : State
        data object Failed : State
    }

    private const val TAG = "SpaceMusic"
    private const val DAY_MS = 86_400_000L
    private const val ARTISTS_AT_ONCE = 40
    private const val NAMED_AT_ONCE = 10
    private const val TITLES_EACH = 4
    private const val PAGE = 100
    private const val MOST_PAGES = 6

    /** An album this short in the library is the single of that name. */
    private const val SINGLE_TRACKS = 2

    /** Credited on thousands of samplers, and nobody's favourite. */
    private val nobody = setOf("variousartists", "various", "unknownartist", "unknown", "variosartistas", "váriosartistas".plain(), "soundtrack")

    private val json = Json { ignoreUnknownKeys = true }
    private val asking = Mutex()

    /** The answers of a look cut short, for the next try to go on from. */
    private val answered = HashMap<String, List<JsonObject>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var file: File? = null

    private val stored = MutableStateFlow(Stored())
    internal val kept: StateFlow<Stored> = stored.asStateFlow()
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    suspend fun init(context: Context) = open(File(context.filesDir, "release-calendar.json"))

    internal suspend fun open(from: File) = withContext(Dispatchers.IO) {
        if (file == from) return@withContext
        stored.value = runCatching { json.decodeFromString(Stored.serializer(), from.readText()) }.getOrDefault(Stored())
        file = from
    }

    /** The first month of the half year [month] is in. */
    internal fun halfOf(month: YearMonth): YearMonth = YearMonth.of(month.year, if (month.monthValue <= 6) 1 else 7)

    internal fun Stored.releasesOf(month: YearMonth): List<Release> =
        halves[halfOf(month).toString()]?.releases.orEmpty().filter { it.month == month }

    /** The library's artists: whoever has an album in it. */
    internal fun followed(albums: List<SubsonicAlbum>): List<Followed> =
        albums.filter { !it.artistId.isNullOrBlank() && it.artist.isNotBlank() && it.artist.key() !in nobody }
            .groupBy { it.artistId.orEmpty() }
            .map { (id, own) ->
                // The longest names first: "Untitled" tells no two artists apart.
                Followed(id, own.first().artist, own.map { AlbumNames.base(it.name) }.distinct().sortedByDescending { it.length }.take(TITLES_EACH))
            }
            .sortedBy { it.id }

    /** Whether the half [month] is in has to be asked for, or asked for again. */
    internal fun isDue(month: YearMonth, artists: List<Followed>, now: Long = System.currentTimeMillis()): Boolean {
        val half = stored.value.halves[halfOf(month).toString()] ?: return artists.isNotEmpty()
        // The past is still being written down, only slower.
        val over = halfOf(month).plusMonths(6) <= YearMonth.now()
        return artists.isNotEmpty() && (half.who != whoOf(artists) || now - half.at > if (over) 30 * DAY_MS else DAY_MS)
    }

    private fun whoOf(artists: List<Followed>) = artists.map { it.id to it.name }.hashCode()

    /** [refresh], for longer than the page that asked is open: turning back to it should find it done. */
    internal fun look(month: YearMonth, artists: List<Followed>) {
        scope.launch { refresh(month, artists) }
    }

    /** Asks for the half year [month] is in. What is kept stays when it cannot be asked for. */
    internal suspend fun refresh(month: YearMonth, artists: List<Followed>, force: Boolean = false) = asking.withLock {
        if (artists.isEmpty() || (!force && !isDue(month, artists))) return@withLock
        val first = halfOf(month)
        try {
            val byName = artists.groupBy { it.name.key() }
            val hits = hits(first, artists)
            val known = stored.value.artists + identify(hits, byName)
            val releases = releases(hits, byName, known)
            stored.value = Stored(
                artists = known.filterKeys(byName::containsKey),
                halves = stored.value.halves + (first.toString() to Half(System.currentTimeMillis(), whoOf(artists), releases)),
            )
            answered.clear()
            save()
            _state.value = State.Idle
        } catch (failure: IOException) {
            TrackLog.d(TAG, "release calendar put off: ${failure.message}")
            _state.value = State.Failed
        } finally {
            // Left in the middle, it is not looking any more.
            if (_state.value is State.Looking) _state.value = State.Idle
        }
    }

    private suspend fun hits(first: YearMonth, artists: List<Followed>): List<JsonObject> {
        val span = "firstreleasedate:[${first.atDay(1)} TO ${first.plusMonths(5).atEndOfMonth()}]"
        val groups = artists.map { it.name }.distinct().chunked(ARTISTS_AT_ONCE)
        return groups.flatMapIndexed { index, names ->
            _state.value = State.Looking(index, groups.size)
            val query = "(${names.joinToString(" OR ") { "artistname:${it.phrase()}" }}) AND $span"
            answered[query] ?: buildList {
                for (page in 0 until MOST_PAGES) {
                    val rows = MusicBrainz.searchGroups(query, PAGE, page * PAGE)
                    addAll(rows)
                    if (rows.size < PAGE) break
                }
            }.also { answered[query] = it }
        }
    }

    /** Everyone credited on a release: the name they go by on it and their own, and their id. */
    private fun JsonObject.credits(): List<Pair<Set<String>, String>> =
        list("artist-credit").filterIsInstance<JsonObject>().mapNotNull { credit ->
            val artist = credit.obj("artist") ?: return@mapNotNull null
            val id = artist.text("id") ?: return@mapNotNull null
            setOfNotNull(credit.text("name")?.key(), artist.text("name")?.key()) to id
        }

    /**
     * Which of the artists called the same is the library's: the one who made
     * the albums it has. Asked once for each artist and only of those with
     * something out.
     */
    private suspend fun identify(hits: List<JsonObject>, byName: Map<String, List<Followed>>): Map<String, String> {
        val unknown = hits.flatMap { hit -> hit.credits().flatMap { it.first } }.distinct()
            .filter { it in byName && it !in stored.value.artists }
        return unknown.chunked(NAMED_AT_ONCE).flatMap { names ->
            val query = names.flatMap { byName.getValue(it) }.filter { it.titles.isNotEmpty() }.joinToString(" OR ") { artist ->
                "(artistname:${artist.name.phrase()} AND releasegroup:(${artist.titles.joinToString(" OR ") { it.phrase() }}))"
            }
            val found = if (query.isEmpty()) emptyList() else MusicBrainz.searchGroups(query, PAGE, 0)
            names.mapNotNull { name ->
                val titles = byName.getValue(name).flatMap { it.titles }.mapTo(HashSet()) { it.key() }
                found.filter { AlbumNames.base(it.text("title").orEmpty()).key() in titles }
                    .flatMap { hit -> hit.credits().filter { name in it.first }.map { it.second } }
                    .groupingBy { it }.eachCount().maxByOrNull { it.value }
                    ?.let { name to it.key }
            }
        }.toMap()
    }

    private fun releases(hits: List<JsonObject>, byName: Map<String, List<Followed>>, known: Map<String, String>): List<Release> {
        // Of those nobody could tell apart, only the ones there is a single one of.
        val namesakes = hits.flatMap { hit -> hit.credits().flatMap { (names, id) -> names.map { it to id } } }
            .groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
        return hits.distinctBy { it.text("id") }.mapNotNull { hit ->
            val ours = hit.credits().flatMap { (names, id) ->
                names.filter { it in byName && (known[it] ?: namesakes.getValue(it).singleOrNull()) == id }.flatMap { byName.getValue(it) }
            }.distinct()
            val date = hit.text("first-release-date").orEmpty()
            // A year alone has no page to be on.
            if (ours.isEmpty() || date.length < 7 || runCatching { if (date.length >= 10) LocalDate.parse(date) else YearMonth.parse(date) }.isFailure) {
                return@mapNotNull null
            }
            Release(
                id = hit.text("id") ?: return@mapNotNull null,
                title = hit.text("title").orEmpty(),
                artist = hit.list("artist-credit").filterIsInstance<JsonObject>()
                    .joinToString("") { it.text("name").orEmpty() + it.text("joinphrase").orEmpty() },
                artistIds = ours.map { it.id },
                date = date,
                kind = when {
                    // Live, compilation, remix, demo: not a new record of theirs.
                    hit.list("secondary-types").isNotEmpty() -> Kind.OTHER
                    else -> when (hit.text("primary-type")?.lowercase()) {
                        "album" -> Kind.ALBUM
                        "ep" -> Kind.EP
                        "single" -> Kind.SINGLE
                        else -> Kind.OTHER
                    }
                },
            )
        }.sortedWith(compareBy({ it.date }, { it.artist.lowercase() }, { it.title }))
    }

    /** What the library has, by what a release of it would be called. */
    internal class Shelf(albums: List<SubsonicAlbum>, songs: List<SubsonicSong>) {
        private val albums = albums.groupBy { it.artistId to AlbumNames.base(it.name).key() }
        private val songs = songs.groupBy({ it.artistId to it.title.bare() }, { it.albumId })

        /** The library's album that is [release], or that a single is on. */
        fun albumOf(release: Release): String? = release.artistIds.firstNotNullOfOrNull { artist ->
            val same = albums[artist to AlbumNames.base(release.title).key()].orEmpty()
            when (release.kind) {
                Kind.ALBUM -> same.firstOrNull { it.songCount > SINGLE_TRACKS }?.id
                Kind.SINGLE -> same.firstOrNull()?.id ?: songs[artist to release.title.substringBefore(" / ").bare()]?.firstNotNullOfOrNull { it }
                else -> same.firstOrNull()?.id
            }
        }

        /** A title without its guests. */
        private fun String.bare() = AlbumNames.base(replace(guests, "")).key()
    }

    private val guests = Regex("\\s*[(\\[]?\\b(?:feat|ft|featuring)\\b\\.?.*$", RegexOption.IGNORE_CASE)

    internal fun statusOf(release: Release, inLibrary: Boolean, today: LocalDate): Status = when {
        inLibrary -> Status.IN_LIBRARY
        release.day?.let { it > today } ?: (release.month > YearMonth.from(today)) -> Status.UPCOMING
        else -> Status.MISSING
    }

    /** Names in signs alone have no letters to compare. */
    private fun String.key(): String = plain().ifEmpty { trim().lowercase() }
    private fun String.phrase(): String = "\"${replace("\\", " ").replace("\"", " ")}\""

    private suspend fun save() = withContext(Dispatchers.IO) {
        val target = file ?: return@withContext
        runCatching {
            val pending = File(target.parentFile, "${target.name}.tmp")
            pending.writeText(json.encodeToString(Stored.serializer(), stored.value))
            if (!pending.renameTo(target)) throw IOException("could not replace ${target.name}")
        }.onFailure { TrackLog.w(TAG, "release calendar not kept: ${it.message}") }
    }
}
