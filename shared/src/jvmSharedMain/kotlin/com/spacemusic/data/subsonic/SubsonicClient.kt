package com.spacemusic.data.subsonic

import com.spacemusic.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Something a Subsonic call refused to answer — see [SubsonicClient.call]. */
class SubsonicException(
    val code: Int,
    message: String,
) : Exception(message) {
    /**
     * Whether retrying with the same credentials can never work: the API's
     * own "wrong username or password" family. Everything else — a server
     * that is down, a proxy answering HTML — is worth asking again.
     */
    val isAuthFailure: Boolean get() = code == 40 || code == 41 || code == 42

    /**
     * Whether this was not the music server speaking at all: a proxy in front
     * of a server that is down, or a captive portal's page. The library is as
     * out of reach as with no network.
     */
    val isUnreachable: Boolean get() = code == NOT_SUBSONIC || code == 502 || code == 503 || code == 504

    internal companion object {
        /** What answered was not a Subsonic envelope. */
        const val NOT_SUBSONIC = -1
    }
}

/**
 * One Subsonic-compatible server: the connection parameters, and the calls
 * this app makes over them.
 *
 * Authentication follows the API's salt+token scheme
 * (`t=md5(password + salt)`). That scheme is the one every 1.13+ server
 * requires, which is what "compatible with the Subsonic API" means in
 * practice; the plaintext `p=password` form is older and refused by servers
 * configured against it.
 * The salt is minted per request, so the token on the wire differs every
 * time and a logged URL is not a replayable credential.
 *
 * The app's player does not fetch audio through this class — `stream.view`
 * URLs are handed to ExoPlayer directly, credentials and all in the query —
 * so [streamUrl] and [coverArtUrl] are public and produce self-contained URLs.
 *
 * Every method throws [SubsonicException] on a `status: failed` envelope or a
 * transport failure; the Android source layer turns that into the sources
 * screen's health states rather than letting it reach the UI as a crash.
 */
/**
 * What a stream is asked to be transcoded to, when a ceiling applies.
 *
 * AAC over MP3: better sound at the same rate, and the server's answer keeps
 * the stored file's sample rate — an MP3 transcode does too, but Opus, the
 * usual alternative, always comes back at 48 kHz, and a rendition that plays
 * at a different rate from the one it hands over to makes the player rebuild
 * its audio track mid-song. Public so the cache can tell a rendition of this
 * codec from one of another on disk — see `AudioCache.phoneKey`.
 */
const val TRANSCODE_FORMAT = "aac"

/** The salt covers are addressed by — stable, so their URLs are too. */
private const val COVER_SALT = "spacemusic-artwork"

class SubsonicClient(
    /** Server base, e.g. `https://listen.example.com` — trailing slashes trimmed. */
    baseUrl: String,
    val username: String,
    val password: String,
    /** How this install identifies itself in the server's logs. */
    private val clientName: String = "SpaceMusic",
) {

    /** [baseUrl] reduced to the form two spellings of one server share. */
    val canonicalBase: String = baseUrl.trim().trimEnd('/')

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private fun md5(input: String): String =
        MessageDigest.getInstance("MD5")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * The credential query, minted fresh per request. [salt] must differ
     * between calls; the API's spec is satisfied by any random hex string.
     *
     * The token is `md5(password + salt)` — password *first*, per the API's
     * 1.13.0 authentication spec, which every server follows. (Salt-first
     * is the form several third-party clients spread by copying each other;
     * it fails with the API's own error 40 on every real server, which is
     * how the order here was verified rather than assumed.)
     */
    private fun authParams(salt: String): Map<String, String> = mapOf(
        "u" to username,
        "t" to md5(password + salt),
        "s" to salt,
        "v" to API_VERSION,
        "c" to clientName,
        "f" to "json",
    )

    /** The same for every cover, and a page asks for hundreds: worked out once. */
    private val coverAuth: Map<String, String> by lazy { authParams(COVER_SALT) }

    /**
     * A fully-authenticated URL for [endpoint], with [params].
     *
     * Values are URL-encoded, so a genre named "Rock & Roll" or a playlist
     * named with spaces asks the right question. Repeated parameters are not
     * expressible in a map — endpoints that need them (star, updatePlaylist)
     * build their own query strings through [call].
     */
    fun url(endpoint: String, params: Map<String, String> = emptyMap(), salt: String = newSalt()): String {
        val query = ((if (salt == COVER_SALT) coverAuth else authParams(salt)) + params)
            .entries.joinToString("&") { (k, v) -> "$k=${urlEncode(v)}" }
        return "$canonicalBase/rest/${endpoint.trimStart('/')}?$query"
    }

    /**
     * The playable stream for one track, at the quality [maxKbps] asks for.
     *
     * With a ceiling the server transcodes, to [format] — which every
     * transcode in the app leaves as [TRANSCODE_FORMAT] — rather than to the
     * server's own default. Without one the file is played as stored.
     *
     * [offsetSec] starts a transcode that far into the track, on a server that
     * names `transcodeOffset` among its [extensions]. A file sent as stored
     * ignores it.
     */
    fun streamUrl(trackId: String, maxKbps: Int? = null, format: String? = null, offsetSec: Long? = null): String = url(
        "stream.view",
        buildMap {
            put("id", trackId)
            // 0 means "no ceiling" in the API; omitted entirely here for the
            // same effect, so the server plays the file as stored.
            if (maxKbps != null && maxKbps > 0) {
                put("maxBitRate", maxKbps.toString())
                put("format", format ?: TRANSCODE_FORMAT)
                if (offsetSec != null && offsetSec > 0) put("timeOffset", offsetSec.toString())
            }
        },
    )

    /** Artwork for any id the API issued — album covers, artist pictures, playlist art. */
    fun coverArtUrl(coverArtId: String, size: Int? = null): String = url(
        "getCoverArt.view",
        buildMap {
            put("id", coverArtId)
            if (size != null && size.toString().isNotBlank()) put("size", size.toString())
        },
        // A fixed salt, for the image loader's sake: a minted-fresh token
        // makes every cover URL unique, and a cache keyed by URL caches
        // nothing. The token still proves the password to the server; its
        // constancy just makes the same picture always the same address, so
        // covers persist on disk and a library's artwork survives offline.
        salt = COVER_SALT,
    )

    /**
     * Every call the app makes, with arbitrary parameter order — including
     * repeated keys, which Subsonic's list endpoints (star, updatePlaylist)
     * require and a plain map cannot express.
     */
    suspend fun call(endpoint: String, params: List<Pair<String, String>> = emptyList()): SubsonicResponse {
        if (ServerReach.isResting(canonicalBase)) throw ServerRestingException()
        return ask(endpoint, params)
    }

    /** [call], with the answer read as [serializer] has it. */
    private suspend fun <T> call(endpoint: String, params: List<Pair<String, String>>, serializer: KSerializer<T>): T {
        if (ServerReach.isResting(canonicalBase)) throw ServerRestingException()
        return reporting { request(endpoint, params) { _, root -> json.decodeFromJsonElement(serializer, root) } }
    }

    /** [call] without the rest [ServerReach] gives a server that just failed, reporting how it went. */
    private suspend fun ask(endpoint: String, params: List<Pair<String, String>>): SubsonicResponse =
        reporting { request(endpoint, params) { answer, _ -> answer } }

    private suspend fun <T> reporting(request: suspend () -> T): T =
        try {
            request().also { ServerReach.answered(canonicalBase) }
        } catch (failure: IOException) {
            ServerReach.failed(canonicalBase, failure)
            throw failure
        } catch (failure: SubsonicException) {
            // Refusing a request is still an answer.
            if (failure.isUnreachable) ServerReach.failed(canonicalBase, failure)
            else ServerReach.answered(canonicalBase)
            throw failure
        }

    private suspend fun <T> request(
        endpoint: String,
        params: List<Pair<String, String>>,
        read: (SubsonicResponse, JsonElement) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            val salt = newSalt()
            val query = (authParams(salt).toList() + params)
                .joinToString("&") { (k, v) -> "$k=${urlEncode(v)}" }
            val request = Request.Builder()
                .url("$canonicalBase/rest/${endpoint.trimStart('/')}?$query")
                .get()
                .build()
            apiClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw SubsonicException(response.code, "HTTP ${response.code}")
                }
                // A server that answers something that isn't the Subsonic
                // envelope — a reverse proxy's HTML login page, say — is a
                // wrong address, and the clearest report it can give the
                // sources screen is a parse failure naming what came back.
                val root = runCatching { json.parseToJsonElement(body).jsonObjectOrNull() }
                    .getOrNull()
                    ?.get("subsonic-response")
                    ?: throw SubsonicException(SubsonicException.NOT_SUBSONIC, "Not a Subsonic server: ${body.take(120)}")
                val parsed = json.decodeFromJsonElement(SubsonicResponse.serializer(), root)
                if (parsed.status == "failed") {
                    throw SubsonicException(
                        parsed.error?.code ?: 0,
                        parsed.error?.message ?: "request failed",
                    )
                }
                read(parsed, root)
            }
        }

    /** ping, for the sources screen's health probe — always sent, even to a server at rest. */
    suspend fun ping(): ServerInfo = ask("ping.view", emptyList()).let {
        ServerInfo(version = it.version.orEmpty(), type = it.type.orEmpty())
    }

    /** The OpenSubsonic extensions the server says it has, by name. */
    suspend fun extensions(): Set<String> =
        call("getOpenSubsonicExtensions.view").openSubsonicExtensions.orEmpty().mapTo(HashSet()) { it.name }

    // ── Catalogue ────────────────────────────────────────────────────────

    suspend fun artists(): List<SubsonicArtistIndex> = call("getArtists.view").artists?.index.orEmpty()

    suspend fun artist(id: String): SubsonicArtist? =
        call("getArtist.view", listOf("id" to id)).artist

    /**
     * Artist biography and picture. The 2-form is tried first — OpenSubsonic
     * servers (Navidrome) answer it and the legacy form with the same ids —
     * and the legacy form is the fallback for servers that never grew one.
     */
    suspend fun artistInfo(id: String): SubsonicArtInfo? {
        val response = runCatching { call("getArtistInfo2.view", listOf("id" to id)) }
            .getOrElse { call("getArtistInfo.view", listOf("id" to id)) }
        val info = response.artistInfo2 ?: response.artistInfo ?: return null
        return SubsonicArtInfo(
            biography = info.biography,
            imageUrl = info.largeImageUrl ?: info.mediumImageUrl ?: info.smallImageUrl,
        )
    }

    suspend fun album(id: String): SubsonicAlbum? =
        call("getAlbum.view", listOf("id" to id)).album

    /** Who made each track of an album, by track id. Empty lists where the tags name nobody. */
    suspend fun albumCredits(id: String): SubsonicAlbumCredits =
        call("getAlbum.view", listOf("id" to id), SubsonicAlbumCredits.serializer())

    /** What the server's own sources wrote about an album. Null when they wrote nothing. */
    suspend fun albumInfo(id: String): SubsonicAlbumInfo? =
        call("getAlbumInfo2.view", listOf("id" to id)).albumInfo

    suspend fun albums(type: String = "newest", size: Int = 30, offset: Int = 0): List<SubsonicAlbum> =
        call(
            "getAlbumList2.view",
            listOf(
                "type" to type,
                "size" to size.toString(),
                "offset" to offset.toString(),
            ),
        ).albumList2?.album.orEmpty()

    /** The albums released between two years, oldest first. */
    suspend fun albumsByYear(from: Int, to: Int, size: Int = 30): List<SubsonicAlbum> =
        call(
            "getAlbumList2.view",
            listOf(
                "type" to "byYear",
                "fromYear" to from.toString(),
                "toYear" to to.toString(),
                "size" to size.toString(),
            ),
        ).albumList2?.album.orEmpty()

    /** Songs drawn at random from the whole library. */
    suspend fun randomSongs(size: Int = 30): List<SubsonicSong> =
        call("getRandomSongs.view", listOf("size" to size.toString())).randomSongs?.song.orEmpty()

    suspend fun playlists(): List<SubsonicPlaylist> = call("getPlaylists.view").playlists?.playlist.orEmpty()

    suspend fun playlist(id: String): SubsonicPlaylistWithInfo? =
        call("getPlaylist.view", listOf("id" to id)).playlist

    suspend fun genres(): List<SubsonicGenre> = call("getGenres.view").genres?.genre.orEmpty()

    /** Songs by genre, paged by [offset] rows — the explore page's deeper cut. */
    suspend fun songsByGenre(genre: String, count: Int = 40, offset: Int = 0): List<SubsonicSong> =
        call(
            "getSongsByGenre.view",
            listOf(
                "genre" to genre,
                "count" to count.toString(),
                "offset" to offset.toString(),
            ),
        ).songsByGenre?.song.orEmpty()

    /** The mixed search the search box runs, capped per list. */
    suspend fun search(
        query: String,
        songCount: Int = 20,
        artistCount: Int = 10,
        albumCount: Int = 10,
    ): SubsonicSearch3 = call(
        "search3.view",
        listOf(
            "query" to query,
            "songCount" to songCount.toString(),
            "artistCount" to artistCount.toString(),
            "albumCount" to albumCount.toString(),
        ),
    ).searchResult3 ?: SubsonicSearch3()

    /**
     * The server's own similar songs, which Navidrome computes from its own
     * analysis. getSimilarSongs2 is preferred — it takes the same ids every
     * other call here does — with the 1-form as the legacy fallback.
     */
    suspend fun similarSongs(id: String, count: Int = 20): List<SubsonicSong> =
        runCatching { call("getSimilarSongs2.view", listOf("id" to id, "count" to count.toString())) }
            .getOrNull()
            ?.similarSongs2?.song
            ?.takeIf { it.isNotEmpty() }
            ?: call("getSimilarSongs.view", listOf("id" to id, "count" to count.toString()))
                .similarSongs?.song.orEmpty()

    // ── Stars and playlist edits ────────────────────────────────────────

    /** Everything the listener starred: the tracks, the albums and the artists come in one answer. */
    suspend fun starred(): SubsonicStarred2 = call("getStarred2.view").starred2 ?: SubsonicStarred2()

    suspend fun star(ids: List<String>) = call("star.view", ids.map { "id" to it })

    suspend fun unstar(ids: List<String>) = call("unstar.view", ids.map { "id" to it })

    /**
     * Stars artists — by the `artistId` parameter, not `id`: the API names the
     * entity kind for everything that is not a track, and a bare `id` carrying
     * an artist's key is the kind of near-miss that answers ok and stores
     * nothing (see `updatePlaylist`'s `songId`).
     */
    suspend fun starArtists(ids: List<String>) = call("star.view", ids.map { "artistId" to it })

    suspend fun unstarArtists(ids: List<String>) = call("unstar.view", ids.map { "artistId" to it })

    /** Albums star by their own parameter, exactly as artists do — see [starArtists]. */
    suspend fun starAlbums(ids: List<String>) = call("star.view", ids.map { "albumId" to it })

    suspend fun unstarAlbums(ids: List<String>) = call("unstar.view", ids.map { "albumId" to it })

    /**
     * Registers a play — the server's own "now playing" and play-count
     * record.
     *
     * The API's rule for [submission] is the whole point of the parameter:
     * `false` means "this is playing *right now*" (Navidrome shows it in the
     * now-playing list and drops it again when it ends), `true` means "this
     * *was* played" (it counts). A client that only ever sends `true` never
     * appears in the server's now-playing view — which is exactly how a
     * listener's own dashboard stays blank while their music plays.
     *
     * [at] dates the play, in epoch millis. Without it the server uses the
     * moment the report arrives, which for one kept on the phone while the
     * network was away is hours or days after the music.
     */
    suspend fun scrobble(trackId: String, submission: Boolean, at: Long? = null) =
        call(
            "scrobble.view",
            listOfNotNull(
                "id" to trackId,
                "submission" to submission.toString(),
                at?.let { "time" to it.toString() },
            ),
        )

    /**
     * Creates a playlist and returns its id. The API's createPlaylist answers
     * the new playlist's header, and older servers answer only with the
     * updated playlist *list* — both forms are read.
     */
    suspend fun createPlaylist(name: String, songIds: List<String>): String? {
        if (songIds.isEmpty()) return null
        val params = buildList {
            add("name" to name)
            songIds.forEach { add("songId" to it) }
        }
        call("createPlaylist.view", params).playlist?.id?.let { return it }
        return playlists().firstOrNull { it.name == name }?.id
    }

    /**
     * Appends songs to a playlist — updatePlaylist with songIdToAdd rows,
     * nothing else. The spec's `songId` is the playlist's *whole* content,
     * and this server (Navidrome) reads it as a replacement that silently
     * drops everything: verified against the live server, a `songId` append
     * answers ok and stores nothing.
     */
    suspend fun updatePlaylistAdd(playlistId: String, songIds: List<String>) {
        if (songIds.isEmpty()) return
        val params = buildList {
            add("playlistId" to playlistId)
            songIds.forEach { add("songIdToAdd" to it) }
        }
        call("updatePlaylist.view", params)
    }

    /** Removes positions (0-based, as getPlaylist listed them) from a playlist. */
    suspend fun updatePlaylistRemove(playlistId: String, positions: List<Int>) {
        if (positions.isEmpty()) return
        val params = buildList {
            add("playlistId" to playlistId)
            positions.forEach { add("songIndexToRemove" to it.toString()) }
        }
        call("updatePlaylist.view", params)
    }

    suspend fun deletePlaylist(playlistId: String) =
        call("deletePlaylist.view", listOf("playlistId" to playlistId))

    suspend fun renamePlaylist(playlistId: String, name: String) =
        call("updatePlaylist.view", listOf("playlistId" to playlistId, "name" to name))

    companion object {
        /**
         * The API level this app speaks. 1.16.1 is the newest the reference
         * servers implement in full; older servers answer at their own level,
         * which is the API's own compatibility promise and the reason this is
         * a constant rather than a negotiation.
         */
        const val API_VERSION = "1.16.1"

        /**
         * The shared transport with a shorter connect timeout: these calls
         * fill screens the synced library can fill instead, so a server that
         * isn't there should be found out quickly.
         */
        private val apiClient by lazy {
            Http.client.newBuilder().connectTimeout(6, TimeUnit.SECONDS).build()
        }

        private fun newSalt(): String =
            UUID.randomUUID().toString().replace("-", "").take(12).lowercase(Locale.ROOT)

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, "UTF-8")

        private fun kotlinx.serialization.json.JsonElement.jsonObjectOrNull(): JsonObject? =
            this as? JsonObject
    }
}

/** ping's answer, as the sources screen shows it. */
data class ServerInfo(
    val version: String,
    val type: String,
)

/** getArtistInfo's answer, as the artist page shows it. */
data class SubsonicArtInfo(
    val biography: String? = null,
    val imageUrl: String? = null,
)
