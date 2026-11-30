package com.music.bitchord.data.scrobbling

import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.Http
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.stats.ListeningStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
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
 * Each service is walked page by page, newest first, back to the Replay's
 * own horizon — it keeps [HORIZON_MONTHS] months, and asking for more is
 * bandwidth for a page nothing draws. The import is resumable in the only
 * sense that matters: a listen is one entry, and re-running adds to what is
 * there, so a run twice over counts a play twice — the button is offered
 * once, and says so.
 */
object ScrobbleHistoryImporter {

    private const val TAG = "ScrobbleHistory"

    /** The Replay keeps 36 months; a play older than that is never drawn. */
    private const val HORIZON_MONTHS = 36

    /** A page per request; the APIs cap well below these. */
    private const val LASTFM_PAGE = 200
    private const val LISTENBRAINZ_PAGE = 1000

    /** ListenBrainz asks for one call a second — the walk paces itself. */
    private const val LISTENBRAINZ_PACE_MS = 1_100L

    /**
     * Minutes credited to an imported play whose real length the service did
     * not record. The Replay's charts are drawn on time, and a play with no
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
        run("Last.fm") { progress ->
            val since = horizonSeconds()
            var page = 1
            var total = 0
            while (true) {
                val root = json.parseToJsonElement(LastFM.getRecentTracks(user, since, page)).jsonObject
                root["error"]?.let { error(it.jsonPrimitive.contentOrNull ?: "Last.fm error") }
                val recent = root["recenttracks"]?.jsonObject ?: break
                for (listen in lastFmListens(recent["track"])) {
                    record(listen.artist, listen.title, listen.album, listen.playedAtMillis)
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
        run("ListenBrainz") { progress ->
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
                    record(listen.artist, listen.title, listen.album, listen.playedAtMillis)
                    total++
                }
                progress(total)
                // Pages walk back in time by the oldest listen each one held.
                val oldest = listens.minOf { it.jsonObject["listened_at"]?.jsonPrimitive?.longOrNull ?: before }
                if (oldest <= since || listens.size < 2) break
                before = oldest - 1
                // One call a second, as the service asks.
                kotlinx.coroutines.delay(LISTENBRAINZ_PACE_MS)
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

    // ── Shared walk ─────────────────────────────────────────────────────

    /**
     * Runs [block] with a progress callback and settles the state — the
     * history's months are opened in turn during the walk, and the live
     * sampler's month is opened again at the end.
     */
    private suspend fun run(service: String, block: suspend (progress: (Int) -> Unit) -> Int) {
        _state.value = State.Running(service, 0)
        try {
            val imported = withContext(Dispatchers.IO) {
                val total = block { _state.value = State.Running(service, it) }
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

    private fun record(artist: String, title: String, album: String?, atMillis: Long) {
        // An imported listen has no library row to point at, so its id is
        // its own name: the Replay's charts key on it, and it plays nothing.
        val id = "imported:${artist.lowercase()}\u0000${title.lowercase()}"
        ListeningStats.recordAt(
            Song(
                videoId = id,
                title = title,
                artist = artist,
                thumbnailUrl = null,
                albumName = album?.takeIf { it.isNotBlank() },
            ),
            playedMs = ASSUMED_PLAY_MS,
            countsAsPlay = true,
            atMillis = atMillis,
        )
    }

    private fun horizonSeconds(): Long =
        Instant.now().minus(java.time.Period.ofMonths(HORIZON_MONTHS)).epochSecond

    private suspend fun get(url: String, token: String): String = withContext(Dispatchers.IO) {
        Http.client.newCall(
            Request.Builder()
                .url(url)
                .header("Authorization", "Token $token")
                .header("User-Agent", "BitChord (https://github.com/kushagrasinghx/BitChord)")
                .build(),
        ).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) error("HTTP ${response.code}: ${body.take(120)}")
            body
        }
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
}
