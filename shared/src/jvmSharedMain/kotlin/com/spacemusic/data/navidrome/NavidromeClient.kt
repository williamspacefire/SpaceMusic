package com.spacemusic.data.navidrome

import com.spacemusic.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder

/** What a request to Navidrome's own API was refused by — see [NavidromeClient]. */
class NavidromeException(
    val kind: Kind,
    message: String,
) : Exception(message) {
    enum class Kind {
        /** The username or password is wrong — the same credentials the Subsonic calls use. */
        AUTH_REJECTED,

        /** Too many sign-ins from this address in a short while. Worth asking again later. */
        RATE_LIMITED,

        NOT_FOUND,

        /** Someone else's playlist — only its owner or an admin may change it. */
        FORBIDDEN,

        /** The server would not store what was sent. */
        INVALID,

        /** The network, or the server itself — down, timing out, answering 5xx. */
        UNREACHABLE,

        /**
         * An address with no native API behind it: another server, or a proxy
         * that exposes only the Subsonic routes, answering an error or a web
         * page where the API would be.
         */
        NOT_AN_API,
    }

    /** Whether sending the same request again later can work — a moment's failure, not a refusal. */
    val isTransient: Boolean get() = kind == Kind.RATE_LIMITED || kind == Kind.UNREACHABLE
}

/**
 * Where the client keeps its session token between calls and between
 * launches. A token outlives the process — Navidrome's lasts two days and is
 * extended by every answer — and sign-ins are rate-limited by address, so a
 * client that signed in at each launch could find itself locked out of its
 * own server.
 */
interface NavidromeSessionStore {
    fun read(): String?
    fun write(token: String?)

    /** A store for one process — tests, and callers with nowhere to keep it. */
    object InMemory : NavidromeSessionStore {
        @Volatile private var token: String? = null
        override fun read(): String? = token
        override fun write(token: String?) {
            this.token = token
        }
    }
}

/** A sign-in's answer: the session token, and whose it is. */
data class NavidromeLogin(
    val token: String,
    val userId: String,
    val isAdmin: Boolean,
)

/**
 * One of Navidrome's playlists, as its own API describes it: the Subsonic row
 * plus what Subsonic cannot say — the rules of a smart playlist, and who
 * owns it.
 */
@Serializable
data class NavidromePlaylist(
    val id: String = "",
    val name: String = "",
    val comment: String = "",
    @SerialName("ownerId") val ownerId: String? = null,
    val ownerName: String? = null,
    val public: Boolean = false,
    val songCount: Int = 0,
    val duration: Double = 0.0,
    /** The `.nsp` file an imported playlist came from; empty for one made in a client. */
    val path: String = "",
    /** An imported playlist's "Auto-import": the library scan re-reads its file. */
    val sync: Boolean = false,
    /**
     * The rules that make it a smart playlist, as stored — an object — or
     * null for an ordinary one. Read with `SmartRules.parse`.
     */
    val rules: JsonElement? = null,
    val evaluatedAt: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
) {
    /** The server's own test: rules carrying at least one condition. */
    val isSmart: Boolean
        get() = rules is JsonObject && GROUP_KEYS.any { (rules[it] as? JsonArray)?.isNotEmpty() == true }
}

private val GROUP_KEYS = listOf("all", "any")

/** What the server's accounting says of one track this account has played, in whichever app. */
@Serializable
data class NavidromePlay(
    val id: String = "",
    val playCount: Long? = null,
    /** ISO 8601, in the server's own offset. */
    val playDate: String? = null,
)

/**
 * The dates and MusicBrainz ids of one album. Subsonic answers the original
 * date and the edition's; the plain date tag, which is all most files carry,
 * is only here.
 */
@Serializable
data class NavidromeAlbum(
    val id: String = "",
    /** "2015-06-12", or as much of it as the tag holds. */
    val date: String? = null,
    val originalDate: String? = null,
    val releaseDate: String? = null,
    /** The edition, on MusicBrainz. */
    val mbzAlbumId: String? = null,
    /** The album in all its editions, on MusicBrainz. */
    val mbzReleaseGroupId: String? = null,
)

/** What one track's file has written in it beyond what the server gives a field of its own. */
@Serializable
data class NavidromeSongTags(
    val id: String = "",
    /** By Navidrome's own names for them: "copyright", "mood"… */
    val tags: Map<String, List<String>>? = null,
)

/** Somebody in the credits, and how much of each thing they did. */
@Serializable
data class NavidromePerson(
    val id: String = "",
    val name: String = "",
    /** By role: "producer", "composer"… */
    val stats: Map<String, Count>? = null,
) {
    @Serializable
    data class Count(val songCount: Int = 0, val albumCount: Int = 0)
}

/**
 * The fields one update changes. Anything left out is left alone on the
 * server — it reads only the keys the request carries, so a rename is a
 * request with a name in it and nothing else.
 */
class PlaylistPatch private constructor(private val fields: Map<String, JsonElement>) {
    fun name(value: String) = with("name", JsonPrimitive(value))
    fun comment(value: String) = with("comment", JsonPrimitive(value))
    fun public(value: Boolean) = with("public", JsonPrimitive(value))

    /** The playlist's rules — which is also what makes a playlist a smart one. */
    fun rules(value: JsonObject) = with("rules", value)

    private fun with(key: String, value: JsonElement) = PlaylistPatch(fields + (key to value))

    internal fun toJson() = JsonObject(fields)

    companion object {
        fun empty() = PlaylistPatch(emptyMap())
    }
}

/**
 * Navidrome's own API — the one its web player speaks, under `/api` — for the
 * things the Subsonic API has no way to say: a playlist defined by rules, and
 * which tracks were played last.
 *
 * The Subsonic API lists a smart playlist as an ordinary read-only one. Which
 * playlists are smart, what their rules are, and how to write either exist
 * only here. It is the route every third-party client takes; Navidrome calls
 * it unstable, so the surface used is the smallest that covers the feature —
 * playlists, the played songs, and the sign-in they need — and every answer is
 * read leniently.
 *
 * Authentication is a session token: minted by `POST /auth/login` with the
 * username and password the Subsonic calls already use, and sent as
 * `X-ND-Authorization: Bearer …`. Every answer carries the token renewed in
 * the same header, which is stored. One that has expired or been revoked
 * answers 401; the client then signs in again and sends the call once more.
 *
 * [sessions] holds the token between launches. Sign-ins are limited per
 * address, so the client never signs in while it holds a token.
 */
class NavidromeClient(
    baseUrl: String,
    private val username: String,
    private val password: String,
    private val sessions: NavidromeSessionStore = NavidromeSessionStore.InMemory,
    /** Told about every sign-in, the ones made behind a call included — whose session this is. */
    private val onSignedIn: (NavidromeLogin) -> Unit = {},
) {
    /** Server base as the Subsonic client was given it — under whatever path the server lives. */
    private val base = baseUrl.trim().trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true }
    private val signIn = Mutex()

    /** Signs in and stores the session. Public for the settings screen's probe. */
    suspend fun login(): NavidromeLogin = signIn.withLock { signIn() }

    /** Every playlist this account can see, smart ones carrying their rules. */
    suspend fun playlists(): List<NavidromePlaylist> {
        val answer = call("GET", "/api/playlist?_start=0&_end=1000&_sort=name&_order=ASC")
        if (!answer.ok) throw failure(answer)
        val list = answer.element() as? JsonArray
            ?: throw NavidromeException(NavidromeException.Kind.NOT_AN_API, "Not Navidrome's API")
        return runCatching { json.decodeFromJsonElement(ListSerializer(NavidromePlaylist.serializer()), list) }
            .getOrElse { throw NavidromeException(NavidromeException.Kind.INVALID, "Couldn't read the playlists") }
    }

    /**
     * Rows [start] until [end] of the tracks this account has played, the
     * latest play first. The Subsonic API dates plays too, but only on a track
     * already in hand: it lists albums by their last play and never songs.
     */
    suspend fun played(start: Int, end: Int): List<NavidromePlay> {
        val answer = call("GET", "/api/song?_start=$start&_end=$end&_sort=play_date&_order=DESC")
        if (!answer.ok) throw failure(answer)
        val list = answer.element() as? JsonArray
            ?: throw NavidromeException(NavidromeException.Kind.NOT_AN_API, "Not Navidrome's API")
        return runCatching { json.decodeFromJsonElement(ListSerializer(NavidromePlay.serializer()), list) }
            .getOrElse { throw NavidromeException(NavidromeException.Kind.INVALID, "Couldn't read the plays") }
            .filter { it.id.isNotBlank() && !it.playDate.isNullOrBlank() }
    }

    /** One album's dates and ids, or null when the server has none by that id. */
    suspend fun album(id: String): NavidromeAlbum? {
        val answer = call("GET", "/api/album/${id.encoded()}")
        if (answer.code == 404) return null
        if (!answer.ok) throw failure(answer)
        return answer.parse()?.let { runCatching { json.decodeFromJsonElement(NavidromeAlbum.serializer(), it) }.getOrNull() }
            ?: throw NavidromeException(NavidromeException.Kind.INVALID, "Couldn't read the album")
    }

    /** The tags of each of an album's tracks. The album's own row keeps only a few of them. */
    suspend fun songTags(albumId: String): List<NavidromeSongTags> {
        val answer = call("GET", "/api/song?_start=0&_end=$MOST_TRACKS&album_id=${albumId.encoded()}")
        if (!answer.ok) throw failure(answer)
        val list = answer.element() as? JsonArray
            ?: throw NavidromeException(NavidromeException.Kind.NOT_AN_API, "Not Navidrome's API")
        return runCatching { json.decodeFromJsonElement(ListSerializer(NavidromeSongTags.serializer()), list) }
            .getOrElse { throw NavidromeException(NavidromeException.Kind.INVALID, "Couldn't read the tags") }
    }

    /** Those who did [role] on anything in the library, on the most songs first. */
    suspend fun people(role: String, most: Int): List<NavidromePerson> =
        list("/api/artist?_start=0&_end=$most&_sort=song_count&_order=DESC&role=${role.encoded()}", NavidromePerson.serializer())

    suspend fun person(id: String): NavidromePerson? {
        val answer = call("GET", "/api/artist/${id.encoded()}")
        if (answer.code == 404) return null
        if (!answer.ok) throw failure(answer)
        return answer.parse()?.let { runCatching { json.decodeFromJsonElement(NavidromePerson.serializer(), it) }.getOrNull() }
            ?: throw NavidromeException(NavidromeException.Kind.INVALID, "Couldn't read the person")
    }

    /** The albums [personId] did [role] on. */
    suspend fun albumsBy(role: String, personId: String): List<NavidromeAlbum> =
        list("/api/album?_start=0&_end=$MOST_ALBUMS&_sort=name&_order=ASC&role_${role.encoded()}_id=${personId.encoded()}", NavidromeAlbum.serializer())

    private suspend fun <T> list(path: String, of: KSerializer<T>): List<T> {
        val answer = call("GET", path)
        if (!answer.ok) throw failure(answer)
        val rows = answer.element() as? JsonArray
            ?: throw NavidromeException(NavidromeException.Kind.NOT_AN_API, "Not Navidrome's API")
        return runCatching { json.decodeFromJsonElement(ListSerializer(of), rows) }
            .getOrElse { throw NavidromeException(NavidromeException.Kind.INVALID, "Couldn't read the list") }
    }

    /** One playlist, or null when this account can't see one by that id. */
    suspend fun playlist(id: String): NavidromePlaylist? {
        val answer = call("GET", "/api/playlist/${id.encoded()}")
        if (answer.code == 404) return null
        if (!answer.ok) throw failure(answer)
        return answer.decode() ?: throw NavidromeException(NavidromeException.Kind.INVALID, "Couldn't read the playlist")
    }

    /**
     * Creates a playlist — a smart one when [rules] is given — and answers it
     * as the server stored it.
     */
    suspend fun createPlaylist(
        name: String,
        comment: String = "",
        public: Boolean = false,
        rules: JsonObject? = null,
    ): NavidromePlaylist {
        val body = buildJsonObject {
            put("name", name)
            put("comment", comment)
            put("public", public)
            rules?.let { put("rules", it) }
        }
        val answer = call("POST", "/api/playlist", body)
        if (!answer.ok) throw failure(answer)
        // The create answers only the new id; the rest is read back, so what
        // the caller publishes is the server's record and not a guess at it.
        val id = answer.parse()?.get("id")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw NavidromeException(NavidromeException.Kind.INVALID, "The server didn't say which playlist it made")
        return playlist(id) ?: throw NavidromeException(
            NavidromeException.Kind.INVALID,
            "The server didn't answer for the playlist it just made",
        )
    }

    /** Changes what [patch] names, and nothing else — see [PlaylistPatch]. */
    suspend fun updatePlaylist(id: String, patch: PlaylistPatch): NavidromePlaylist {
        val answer = call("PUT", "/api/playlist/${id.encoded()}", patch.toJson())
        if (!answer.ok) throw failure(answer)
        return answer.decode() ?: throw NavidromeException(NavidromeException.Kind.INVALID, "Couldn't read the playlist back")
    }

    /** Deletes it. One that is already gone is no error: it is as deleted as asked. */
    suspend fun deletePlaylist(id: String) {
        val answer = call("DELETE", "/api/playlist/${id.encoded()}")
        if (!answer.ok && answer.code != 404) throw failure(answer)
    }

    /**
     * One signed-in call. It leaves with the stored token — or a sign-in's,
     * when there is none — and once more with a new one when the server
     * answers 401. The token an answer renews is stored before it returns.
     */
    private suspend fun call(method: String, path: String, body: JsonObject? = null): Answer {
        var token = session()
        var answer = send(method, path, body, token)
        if (answer.code == 401) {
            token = signIn.withLock { signIn() }.token
            answer = send(method, path, body, token)
        }
        answer.renewed?.takeIf { it.isNotBlank() && it != token }?.let(sessions::write)
        return answer
    }

    /** The stored session, signing in only when there isn't one. */
    private suspend fun session(): String =
        sessions.read()?.takeIf { it.isNotBlank() } ?: signIn.withLock {
            // Looked at again under the lock: a second caller that waited on
            // the first one's sign-in must use its token, not add a sign-in.
            sessions.read()?.takeIf { it.isNotBlank() } ?: signIn().token
        }

    private suspend fun signIn(): NavidromeLogin {
        val body = buildJsonObject {
            put("username", username)
            put("password", password)
        }
        val answer = send("POST", "/auth/login", body)
        val text = answer.text
        when {
            answer.code == 401 -> throw NavidromeException(
                NavidromeException.Kind.AUTH_REJECTED,
                answer.error() ?: "Wrong username or password",
            )

            answer.code == 429 -> throw NavidromeException(
                NavidromeException.Kind.RATE_LIMITED,
                "Too many sign-ins from this address, try again in a moment",
            )

            // A server that is there but refuses the route has no such API;
            // one that is failing has one and can't answer.
            answer.code >= 500 -> throw NavidromeException(NavidromeException.Kind.UNREACHABLE, "HTTP ${answer.code}")
            !answer.ok -> throw NavidromeException(NavidromeException.Kind.NOT_AN_API, "HTTP ${answer.code}")
        }
        // An address answering with a web page, or another API, has no native
        // API to speak of — the usual case behind a proxy that exposes only
        // the Subsonic routes.
        val payload = answer.parse() ?: throw NavidromeException(
            NavidromeException.Kind.NOT_AN_API,
            "Not Navidrome's API: ${text.take(80)}",
        )
        val token = payload["token"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw NavidromeException(NavidromeException.Kind.NOT_AN_API, "Not Navidrome's API")
        val login = NavidromeLogin(
            token = token,
            userId = payload["id"]?.jsonPrimitive?.content.orEmpty(),
            isAdmin = payload["isAdmin"]?.jsonPrimitive?.booleanOrNull == true,
        )
        sessions.write(token)
        onSignedIn(login)
        return login
    }

    /** One request on the wire, read whole and closed — nothing blocking is left to the caller's thread. */
    private suspend fun send(method: String, path: String, body: JsonObject? = null, token: String? = null): Answer =
        withContext(Dispatchers.IO) {
            val payload = body?.let { json.encodeToString(JsonObject.serializer(), it).toRequestBody(JSON_MEDIA) }
            val request = Request.Builder()
                .url(base + path)
                .header("Accept", "application/json")
                .apply { if (token != null) header(AUTH_HEADER, "Bearer $token") }
                .method(method, payload)
                .build()
            val response = try {
                Http.client.newCall(request).execute()
            } catch (failure: IOException) {
                throw NavidromeException(
                    NavidromeException.Kind.UNREACHABLE,
                    failure.message ?: "Couldn't reach the server",
                )
            }
            response.use { Answer(it.code, it.header(AUTH_HEADER), it.body?.string().orEmpty()) }
        }

    /** The server's own words for a refusal, when it sent any. */
    private fun failure(answer: Answer): NavidromeException {
        val kind = when (answer.code) {
            401 -> NavidromeException.Kind.AUTH_REJECTED
            403, 409 -> NavidromeException.Kind.FORBIDDEN
            404 -> NavidromeException.Kind.NOT_FOUND
            400, 413, 422 -> NavidromeException.Kind.INVALID
            429 -> NavidromeException.Kind.RATE_LIMITED
            // A server answering with its own failure can be asked again;
            // one refusing the route will refuse it tomorrow too.
            else -> if (answer.code >= 500) NavidromeException.Kind.UNREACHABLE else NavidromeException.Kind.NOT_AN_API
        }
        return NavidromeException(kind, answer.error() ?: "HTTP ${answer.code}")
    }

    /** One answer, already read: the status, the renewed session if any, and the body as text. */
    private inner class Answer(val code: Int, val renewed: String?, val text: String) {
        val ok: Boolean get() = code in 200..299

        fun element(): JsonElement? = runCatching { json.parseToJsonElement(text) }.getOrNull()

        fun parse(): JsonObject? = element() as? JsonObject

        fun decode(): NavidromePlaylist? = parse()?.let { body ->
            runCatching { json.decodeFromJsonElement(NavidromePlaylist.serializer(), body) }.getOrNull()
        }

        fun error(): String? = parse()?.get("error")?.jsonPrimitive?.content
    }

    companion object {
        /** The header the session rides in, both ways. */
        const val AUTH_HEADER = "X-ND-Authorization"

        /** More than any one album has. */
        private const val MOST_TRACKS = 300
        private const val MOST_ALBUMS = 1_000

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /** An id as a path segment may carry it — Navidrome's are URL-safe already; this is for one that isn't. */
        private fun String.encoded(): String = URLEncoder.encode(this, "UTF-8")
    }
}
