package com.spacemusic.data.audiomuse

import com.spacemusic.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** AudioMuse-AI refused or failed to answer — see [AudioMuseClient]. */
class AudioMuseException(message: String) : Exception(message)

/**
 * One AudioMuse-AI server: the recommendation engine this app can point at a
 * Navidrome library to enrich it.
 *
 * AudioMuse-AI is optional in both directions — the app works without it,
 * and it works without the app. What connecting one buys is everything the
 * user's own library cannot say about itself on its own:
 *
 *  - [similarTracks] — sonic similarity, seeded by any track the user owns
 *    ("radio" that stays inside the library);
 *  - [searchByText] — CLAP text-to-audio search: "smooth chill jazz for a
 *    rainy night" as a track list, no metadata matching involved;
 *  - [moods] — the moods AudioMuse found in the library, as playlist seeds;
 *  - [chatPlaylist] — a plain-language request turned into a track list by
 *    the server's own LLM pipeline.
 *
 * Every row that comes back names a track by the media server's item id, so
 * playback goes straight to the Subsonic source — no second catalogue to
 * reconcile. This class never opens audio: it answers with lists.
 *
 * The server may sit behind authentication (its `/auth` issues a JWT cookie).
 * This client does not log in: an [authHeader] configured by the user rides
 * along on every request, which covers both an unauthenticated install and
 * one behind a reverse proxy that issues long-lived tokens.
 */
class AudioMuseClient(
    /** Server base, e.g. `https://audiomuse.example.com`. */
    val baseUrl: String,
    /** A `Authorization: Bearer …` (or `x-api-key`) value, when the server asks for one. */
    private val authHeader: String? = null,
    /** The media-server item ids AudioMuse should scope its answers to. */
    private val readTimeoutSec: Long = 60,
) {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val canonicalBase = baseUrl.trim().trimEnd('/')

    /** One GET with the standard query encoding. */
    private suspend fun get(path: String, params: List<Pair<String, String>> = emptyList()) =
        request("GET", path, params, null)

    private suspend fun post(path: String, body: String) =
        request("POST", path, emptyList(), body)

    private suspend fun request(
        method: String,
        path: String,
        params: List<Pair<String, String>>,
        body: String?,
    ): String = withContext(Dispatchers.IO) {
        val query = params.takeIf { it.isNotEmpty() }
            ?.joinToString(prefix = "?", separator = "&") { (k, v) ->
                "$k=${URLEncoder.encode(v, "UTF-8")}"
            }
            .orEmpty()
        val builder = Request.Builder()
            .url("$canonicalBase/$path$query")
            .method(method, body?.toRequestBody("application/json".toMediaType()))
        authHeader?.takeIf { it.isNotBlank() }?.let { builder.header("Authorization", it) }
        Http.client.newBuilder()
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .build()
            .newCall(builder.build())
            .execute()
            .use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw AudioMuseException("HTTP ${response.code}: ${text.take(200)}")
                }
                text
            }
    }

    private inline fun <reified T> decode(body: String): T =
        json.decodeFromString(
            serializer<T>(),
            body,
        )

    /** The cheapest health probe. */
    suspend fun health(): Boolean =
        runCatching { decode<AudioMuseHealth>(get("api/health")).status == "ok" }
            .getOrDefault(false)

    /** The installed version, for the settings screen. */
    suspend fun version(): String =
        runCatching { decode<AudioMuseVersion>(get("api/version")).appVersion }
            .getOrDefault("")

    /**
     * Which feature backends are enabled and how much of the library they
     * cover. The mood-picker hides itself when nothing here is enabled: an
     * un-analysed library would show moods with zero songs behind them.
     */
    suspend fun models(): AudioMuseModelsResponse =
        decode(get("api/models"))

    // ── Recommendations ──────────────────────────────────────────────────

    /**
     * Sonic similarity from one seed track. [seedItemId] is the media
     * server's own id — the same id the Subsonic source plays.
     */
    suspend fun similarTracks(seedItemId: String, limit: Int = 50): List<AudioMuseTrack> =
        decode(
            get(
                "api/similar_tracks",
                listOf(
                    "item_id" to seedItemId,
                    "n" to limit.toString(),
                ),
            ),
        )

    /**
     * Song Path: an ordered playlist that walks from one track to another
     * through the sonically closest steps, so the two endpoints meet without
     * a jump. Both ids are the media server's own, start and end. The length
     * is asked for exactly (`path_fix_size=true`) — without it the server
     * may answer a shorter walk, and a "25-track path" that arrives with 6
     * reads to the listener as a broken queue.
     */
    suspend fun findPath(
        startSongId: String,
        endSongId: String,
        maxSteps: Int = 25,
    ): List<AudioMuseTrack> = decode<AudioMusePathResponse>(
        get(
            "api/find_path",
            listOf(
                "start_song_id" to startSongId,
                "end_song_id" to endSongId,
                "max_steps" to maxSteps.toString(),
                "path_fix_size" to "true",
            ),
        ),
    ).path

    /**
     * Sonic Fingerprint: the tracks closest to the centroid of what the
     * configured media-server user plays most. The server holds the
     * credentials and reads the play counts itself — there is nothing to
     * pass but the size.
     */
    suspend fun sonicFingerprint(n: Int = 50): List<AudioMuseTrack> =
        decode(get("api/sonic_fingerprint/generate", listOf("n" to n.toString())))

    /**
     * Artist similarity from one seed artist. [seedArtistId] is the media
     * server's own artist id. The rows are track credits, not normalized
     * artist pages — the caller collapses "X feat. Y" to X, drops the seed's
     * own credits and matches the survivors against the library's artists.
     */
    suspend fun similarArtists(seedArtistId: String, limit: Int = 100): List<AudioMuseSimilarArtist> =
        decode(
            get(
                "api/similar_artists",
                listOf(
                    "artist_id" to seedArtistId,
                    "n" to limit.toString(),
                ),
            ),
        )

    /**
     * CLAP text-to-audio search: a natural-language description as a track
     * list from the user's own library. This is the one AudioMuse feature no
     * amount of metadata can stand in for.
     */
    suspend fun searchByText(query: String, limit: Int = 30): List<AudioMuseTrack> =
        decode<AudioMuseSearchResponse>(
            post(
                "api/clap/search",
                json.encodeToString(
                    serializer(),
                    ClapSearchRequest(query = query, limit = limit),
                ),
            ),
        ).results

    /** The moods AudioMuse's clustering found in the library, with song counts. */
    suspend fun moods(): AudioMuseMoods =
        decode(get("api/mood_centroids"))

    /**
     * A plain-language request as a track list, via the server's own LLM
     * pipeline. [n] caps the count; the server's own default applies at 0.
     *
     * The non-streaming form is used deliberately: a playlist is asked for
     * once and consumed as a list, and the streaming form's incremental
     * reasoning buys nothing a queue can render.
     */
    suspend fun chatPlaylist(prompt: String, n: Int = 25): AudioMuseChatBody {
        val body = json.encodeToString(
            serializer(),
            ChatPlaylistRequest(userInput = prompt, n = n, streaming = false),
        )
        return decode<AudioMuseChatResponse>(post("chat/api/chatPlaylist", body)).response
    }

    /**
     * Song Alchemy: a blend of seeds (and optional subtracts) as one ranked
     * list. Both song ids and artist ids are accepted as seeds — an artist
     * id blends the artist's whole catalogue into the centroid.
     */
    suspend fun alchemy(
        addSongIds: List<String> = emptyList(),
        addArtistIds: List<String> = emptyList(),
        subtractSongIds: List<String> = emptyList(),
        n: Int = 50,
    ): List<AudioMuseTrack> {
        if (addSongIds.isEmpty() && addArtistIds.isEmpty()) return emptyList()
        val items = buildList {
            addSongIds.forEach { add(AlchemyItem(id = it, op = "ADD", type = "song")) }
            addArtistIds.forEach { add(AlchemyItem(id = it, op = "ADD", type = "artist")) }
            subtractSongIds.forEach { add(AlchemyItem(id = it, op = "SUBTRACT", type = "song")) }
        }
        val body = json.encodeToString(
            serializer(),
            AlchemyRequest(items = items, n = n),
        )
        // The live server answers {"results": [...]} shaped like
        // similar_tracks rows; both shapes are accepted because the
        // installed version's exact envelope is not contractual.
        return runCatching { decode<AudioMuseSearchResponse>(post("api/alchemy", body)).results }
            .getOrElse { decode(post("api/alchemy", body)) }
    }

    @Serializable
    private data class ClapSearchRequest(
        val query: String,
        val limit: Int,
    )

    @Serializable
    private data class ChatPlaylistRequest(
        @SerialName("userInput") val userInput: String,
        val n: Int,
        val streaming: Boolean = false,
    )

    @Serializable
    private data class AlchemyItem(
        val id: String,
        val op: String,
        val type: String,
    )

    @Serializable
    private data class AlchemyRequest(
        val items: List<AlchemyItem>,
        val n: Int,
    )
}
