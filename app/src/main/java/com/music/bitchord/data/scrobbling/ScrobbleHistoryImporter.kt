package com.music.bitchord.data.scrobbling

import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.subsonic.SubsonicClient
import com.music.bitchord.data.subsonic.SubsonicLibraryCache
import com.music.bitchord.data.subsonic.SubsonicRepository
import com.music.bitchord.data.subsonic.SubsonicSongs

import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.Http
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.data.stats.ListeningStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import java.time.Instant
import java.time.ZoneId

/**
 * Brings a listening history from Last.fm or ListenBrainz into the Replay.
 *
 * The Replay is drawn from what this device's own sampler heard — which, on
 * a fresh install, is nothing. A listener who has scrobbled for years has
 * that history sitting in their scrobbling account, and an import puts it
 * where the Replay reads: every past play lands on the day it happened,
 * counted exactly like one the sampler recorded.
 *
 * ## The listens are matched to the library before they are filed
 *
 * Every scrobble this account ever sent came from the listener's server, so
 * the metadata the library sync downloads answers for them: each unique
 * (artist, title) pair is matched — by the same matcher playback substitutes
 * with — against the songs the offline cache holds, and a match files the
 * listen under the library's own row, with its real length, its cover and
 * its place in the library's charts. A pair the cache cannot place is
 * searched on the server once, then read off MusicBrainz for its length and
 * cover, and only what even MusicBrainz cannot place falls back to an
 * assumed length with no artwork. A pair is resolved once; a track heard a
 * hundred times costs one lookup.
 *
 * Each service is walked page by page, newest first, back to the Replay's
 * own horizon — it keeps [HORIZON_MONTHS] months, and asking for more is
 * bandwidth for a page nothing draws.
 */
object ScrobbleHistoryImporter {

    private const val TAG = "ScrobbleHistory"

    /** The Replay keeps 36 months; a play older than that is never drawn. */
    private const val HORIZON_MONTHS = 36

    /** A page per request; the APIs cap well below these. */
    private const val LASTFM_PAGE = 200
    private const val LISTENBRAINZ_PAGE = 1000

    /** ListenBrainz and MusicBrainz ask for one call a second — the walk paces itself. */
    private const val PACED_CALL_MS = 1_100L

    /**
     * Minutes credited to an imported play whose real length no source
     * recorded. The Replay's charts are drawn on time, and a play with no
     * length would be invisible on them; the length of an average song.
     */
    private const val ASSUMED_PLAY_MS = 3 * 60 * 1000L

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    sealed interface State {
        data object Idle : State
        data class Running(val service: String, val imported: Int) : State
        data class Done(val service: String, val imported: Int) : State
        data class Failed(val service: String, val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** Whether an import is walking right now; a second tap is refused. */
    fun isRunning(): Boolean = _state.value is State.Running

    /** Imports the Last.fm history of the connected account. */
    suspend fun importLastFm() {
        val user = AppSettings.lastfmUsername.value
        if (user.isBlank() || AppSettings.lastfmSessionKey.value.isBlank()) {
            _state.value = State.Failed("Last.fm", "not connected")
            return
        }
        run("Last.fm") { resolver, progress ->
            val since = horizonSeconds()
            var page = 1
            var total = 0
            while (true) {
                val root = json.parseToJsonElement(
                    LastFM.getRecentTracks(user, since, page, LASTFM_PAGE),
                ).jsonObject
                root["error"]?.let { error(it.jsonPrimitive.contentOrNull ?: "Last.fm error") }
                val recent = root["recenttracks"]?.jsonObject ?: break
                for (listen in lastFmListens(recent["track"])) {
                    resolver.listen(listen.artist, listen.title, listen.album, listen.playedAtMillis)
                    total++
                }
                progress(total)
                val pages = recent["@attr"]?.jsonObject?.get("totalPages")?.jsonPrimitive?.intOrNull ?: 1
                if (page >= pages || recent["track"].asObjects().isEmpty()) break
                page++
            }
            total
        }
    }

    /** Imports the ListenBrainz history of the connected account. */
    suspend fun importListenBrainz() {
        val token = AppSettings.listenBrainzToken.value
        if (token.isBlank()) {
            _state.value = State.Failed("ListenBrainz", "not connected")
            return
        }
        run("ListenBrainz") { resolver, progress ->
            // The token names its owner; the history is read under that name.
            val user = json.parseToJsonElement(
                get("https://api.listenbrainz.org/1/validate-token", token),
            ).jsonObject["user_name"]?.jsonPrimitive?.contentOrNull
            if (user.isNullOrBlank()) error("token is not valid")
            val since = horizonSeconds()
            var before = Long.MAX_VALUE / 1000
            var total = 0
            while (true) {
                val url = "https://api.listenbrainz.org/1/user/$user/listens?count=$LISTENBRAINZ_PAGE" +
                    "&max_ts=$before&min_ts=$since"
                val listens = json.parseToJsonElement(get(url, token))
                    .jsonObject["payload"]?.jsonObject?.get("listens").asObjects()
                if (listens.isEmpty()) break
                for (listen in listenBrainzListens(listens)) {
                    resolver.listen(listen.artist, listen.title, listen.album, listen.playedAtMillis)
                    total++
                }
                progress(total)
                // Pages walk back in time by the oldest listen each one held.
                val oldest = listens.minOf { it.jsonObject["listened_at"]?.jsonPrimitive?.longOrNull ?: before }
                if (oldest <= since || listens.size < 2) break
                before = oldest - 1
                kotlinx.coroutines.delay(PACED_CALL_MS)
            }
            total
        }
    }

    // ── Reading a page ──────────────────────────────────────────────────

    /** One finished listen as a history page tells it. */
    data class Listen(val artist: String, val title: String, val album: String?, val playedAtMillis: Long)

    /**
     * The finished listens in a Last.fm page: a track still playing has no
     * date and is not one, and a row missing its artist or title is skipped.
     */
    internal fun lastFmListens(tracks: JsonElement?): List<Listen> =
        tracks.asObjects().mapNotNull { element ->
            val track = element.jsonObject
            val playedAt = track["date"]?.jsonObject?.get("uts")?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val listen = Listen(track.textOf("artist"), track.textOf("name"), track.textOf("album"), playedAt * 1000)
            listen.takeIf { it.artist.isNotBlank() && it.title.isNotBlank() }
        }

    /** The finished listens in a ListenBrainz page — the same reading, its shape. */
    internal fun listenBrainzListens(listens: List<JsonElement>): List<Listen> =
        listens.mapNotNull { element ->
            val listen = element.jsonObject
            val metadata = listen["track_metadata"]?.jsonObject ?: return@mapNotNull null
            val playedAt = listen["listened_at"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val read = Listen(
                metadata.textOf("artist_name"),
                metadata.textOf("track_name"),
                metadata.textOf("release_name"),
                playedAt * 1000,
            )
            read.takeIf { it.artist.isNotBlank() && it.title.isNotBlank() }
        }

    /** A field that is either text or `{ "#text": ... }`, as Last.fm returns both. */
    private fun JsonObject.textOf(key: String): String {
        val value = this[key] ?: return ""
        return (value as? JsonObject)?.get("#text")?.jsonPrimitive?.contentOrNull
            ?: value.jsonPrimitive.contentOrNull
            ?: ""
    }

    /** A field that is a list, or one lone object — the shape a single-item page takes. */
    private fun JsonElement?.asObjects(): List<JsonElement> = when (this) {
        null -> emptyList()
        is JsonArray -> jsonArray
        is JsonPrimitive -> emptyList()
        else -> listOf(this)
    }

    // ── Matching to the library ─────────────────────────────────────────

    /** One imported listen, resolved to the row it is filed under. */
    private data class Resolved(val song: Song, val listenedMs: Long)

    /**
     * Matches an imported listen to the metadata the library sync downloaded.
     *
     * The offline cache is the first and usually the only source — the whole
     * library's songs, with their lengths, covers and ids, are already on the
     * device. A pair it cannot place is searched on the server once, then
     * read off MusicBrainz, and only what even MusicBrainz cannot place falls
     * back to an assumed length with no artwork.
     */
    private class ListenResolver(
        private val subsonic: SubsonicClient?,
        private val serverKey: String,
        /** The cached songs, indexed by normalized artist for the match. */
        private val byArtist: Map<String, List<Song>>,
    ) {
        /** Answers resolved from off the server or MusicBrainz, once each. */
        private val answered = HashMap<String, Resolved?>()

        suspend fun listen(artist: String, title: String, album: String?, playedAtMillis: Long) {
            val resolved =
                // The offline cache's own answer, from the sync's metadata.
                match(byArtist[normalize(artist)].orEmpty(), artist, title)
                    ?.let { song -> Resolved(song, song.durationMillis() ?: ASSUMED_PLAY_MS) }
                    // The server, for a pair the cache's copy misses.
                    ?: resolveOnServer(artist, title)
                        // MusicBrainz, for a track the library does not hold.
                        ?: resolveOnMusicBrainz(artist, title)
                        // Nothing anywhere: an assumed length, no artwork.
                        ?: Resolved(synthetic(artist, title, album), ASSUMED_PLAY_MS)
            ListeningStats.recordAt(resolved.song, resolved.listenedMs, true, playedAtMillis)
        }

        private fun match(candidates: List<Song>, artist: String, title: String): Song? =
            TrackMatcher.best(candidates, TrackMatcher.Target(title = title, artist = artist))

        private suspend fun resolveOnServer(artist: String, title: String): Resolved? {
            val subsonic = subsonic ?: return null
            val key = "server:" + normalize(artist) + "\u0000" + normalize(title)
            if (answered.containsKey(key)) return answered[key]
            val resolved = runCatching {
                val rows = subsonic.search("$title $artist", songCount = 10, artistCount = 0, albumCount = 0).song
                match(rows.map { row -> SubsonicSongs.songOf(row, serverKey, subsonic) }, artist, title)
            }.getOrNull()
                ?.let { song -> Resolved(song, song.durationMillis() ?: ASSUMED_PLAY_MS) }
            answered[key] = resolved
            return resolved
        }

        private suspend fun resolveOnMusicBrainz(artist: String, title: String): Resolved? {
            val key = "mb:" + normalize(artist) + "\u0000" + normalize(title)
            if (answered.containsKey(key)) return answered[key]
            // One look a second, as MusicBrainz asks.
            kotlinx.coroutines.delay(PACED_CALL_MS)
            val resolved = runCatching {
                val safeTitle = title.replace("\"", "")
                val safeArtist = artist.replace("\"", "")
                val query = "recording:\"$safeTitle\" AND artist:\"$safeArtist\""
                val body = get(
                    "https://musicbrainz.org/ws/2/recording?fmt=json&limit=1&query=" +
                        java.net.URLEncoder.encode(query, "UTF-8"),
                    token = "",
                )
                val recording = json.parseToJsonElement(body).jsonObject["recordings"]
                    ?.jsonArray?.firstOrNull()?.jsonObject
                    ?: return@runCatching null
                val lengthMs = recording["length"]?.jsonPrimitive?.longOrNull
                val releaseId = recording["releases"]?.jsonArray?.firstOrNull()
                    ?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
                Resolved(
                    Song(
                        videoId = "mb:" + (recording["id"]?.jsonPrimitive?.contentOrNull ?: key),
                        title = recording["title"]?.jsonPrimitive?.contentOrNull ?: title,
                        artist = artist,
                        thumbnailUrl = releaseId
                            ?.let { "https://coverartarchive.org/release/$it/front-250" },
                        albumName = null,
                    ),
                    lengthMs ?: ASSUMED_PLAY_MS,
                )
            }.onFailure { Log.d(TAG, "MusicBrainz lookup failed for \"$title\": ${it.message}") }
                .getOrNull()
                ?.also { answered[key] = it }
            // Nothing on MusicBrainz either: remembered so a replay costs no
            // second look.
            answered[key] = null
            return null
        }

        private fun synthetic(artist: String, title: String, album: String?): Song =
            Song(
                videoId = "imported:" + normalize(artist) + "\u0000" + normalize(title),
                title = title,
                artist = artist,
                thumbnailUrl = null,
                albumName = album?.takeIf { it.isNotBlank() },
            )
    }

    // ── Shared walk ─────────────────────────────────────────────────────

    /**
     * Runs [block] with a resolver and a progress callback and settles the
     * state — the history's months are opened in turn during the walk, and
     * the live sampler's month is opened again at the end.
     */
    private suspend fun run(
        service: String,
        block: suspend (resolver: ListenResolver, progress: (Int) -> Unit) -> Int,
    ) {
        _state.value = State.Running(service, 0)
        try {
            val imported = withContext(Dispatchers.IO) {
                val resolver = buildResolver()
                val total = block(resolver) { _state.value = State.Running(service, it) }
                ListeningStats.endHistoryImport()
                total
            }
            Log.d(TAG, "$service history imported: $imported listens")
            _state.value = State.Done(service, imported)
        } catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            ListeningStats.endHistoryImport()
            Log.w(TAG, "$service history import failed", failure)
            _state.value = State.Failed(service, failure.message ?: "failed")
        }
    }

    /**
     * Builds the resolver, reading the offline library's songs into memory
     * first — the sync's own metadata is what the match is made against.
     */
    private suspend fun buildResolver(): ListenResolver {
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        val subsonic = SubsonicRepository.client()
        val serverKey = serverKeyOf()
        // The sync's metadata rows, as the app's own songs — the shape the
        // matcher, the Replay and the covers read.
        val byArtist = if (subsonic != null) {
            SubsonicLibraryCache.cachedSongs()
                .filter { !it.artist.isNullOrBlank() }
                .map { row -> SubsonicSongs.songOf(row, serverKey, subsonic) }
                .filter { it.artist.isNotBlank() }
                .groupBy { normalize(it.artist) }
        } else {
            emptyMap()
        }
        return ListenResolver(subsonic, serverKey, byArtist)
    }

    /** Lowercase, accent-free, single-spaced — the match key's spelling. */
    private fun normalize(text: String): String = java.text.Normalizer.normalize(
        text.lowercase().trim(),
        java.text.Normalizer.Form.NFD,
    ).replace(Regex("\\p{Mn}+"), "").replace(Regex("\\s+"), " ")

    /** The packed server key the library's rows carry, when one is active. */
    private fun serverKeyOf(): String =
        SubsonicRepository.activeSource()?.config?.id.orEmpty()

    private fun horizonSeconds(): Long =
        Instant.now().minus(java.time.Period.ofMonths(HORIZON_MONTHS)).epochSecond

    private suspend fun get(url: String, token: String): String = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
        if (token.isNotBlank()) builder.header("Authorization", "Token $token")
        Http.client.newCall(
            builder
                .header("User-Agent", "BitChord (https://github.com/kushagrasinghx/BitChord)")
                .build(),
        ).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) error("HTTP ${response.code}: ${body.take(120)}")
            body
        }
    }
}
