package com.spacemusic.data.albums

import com.spacemusic.BuildConfig
import com.spacemusic.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.text.Normalizer

/**
 * The open encyclopedia of music releases, asked for what a library's own
 * tags leave out: the day an album first came out, and where it is written
 * about.
 *
 * It takes one question a second from each address and answers 503 to more,
 * so every question goes through [ask], which paces them for the whole app.
 */
internal object MusicBrainz {

    /** The album in all its editions, as MusicBrainz knows it. */
    data class ReleaseGroup(val id: String, val firstRelease: String?) {
        val year: Int? get() = firstRelease?.take(4)?.toIntOrNull()
    }

    private const val PACE_MS = 1_100L
    private const val MOST_RETRIES = 3

    /** For one question out of a row of them, where giving up costs the others too. */
    private const val PATIENT_RETRIES = 8
    private val json = Json { ignoreUnknownKeys = true }
    private val turn = Mutex()
    private var askedAt = 0L

    /** Where it is and how long it is given when busy, but for the tests. */
    internal var base = "https://musicbrainz.org"
    internal var busyMs = 2_000L

    /** The album [releaseId] is an edition of. Null when there is no such release. */
    suspend fun groupOfRelease(releaseId: String): ReleaseGroup? =
        ask("/ws/2/release/${releaseId.encoded()}?inc=release-groups&fmt=json")
            ?.obj("release-group")?.let(::groupOf)

    suspend fun group(id: String): ReleaseGroup? =
        ask("/ws/2/release-group/${id.encoded()}?fmt=json")?.let(::groupOf)

    /**
     * The album by its names, when both match to the letter — the first hit of
     * a search is always something, and a wrong day is worse than none. Some
     * artists gave several albums one name: [year], as the library has it,
     * says which, and when it says neither, none is taken. An album's title
     * track is often a single of the same year: [type], as MusicBrainz names
     * it, tells those two apart.
     */
    suspend fun findGroup(title: String, artist: String, year: Int?, type: String? = null): ReleaseGroup? {
        if (title.isBlank() || artist.isBlank()) return null
        val query = "releasegroup:\"${title.quoted()}\" AND artist:\"${artist.quoted()}\""
        val named = ask("/ws/2/release-group?fmt=json&limit=10&query=${query.encoded()}")?.list("release-groups").orEmpty()
            .filterIsInstance<JsonObject>()
            .filter { hit ->
                val credit = hit.list("artist-credit").filterIsInstance<JsonObject>()
                    .joinToString("") { it.text("name").orEmpty() + it.text("joinphrase").orEmpty() }
                hit.text("title").orEmpty().plain() == title.plain() && credit.plain() == artist.plain()
            }
            .let { hits -> hits.filter { it.text("primary-type").equals(type, ignoreCase = true) }.takeIf { type != null && it.isNotEmpty() } ?: hits }
            .mapNotNull(::groupOf)
        val near = named.filter { group -> year != null && group.year?.let { it in year - 1..year + 1 } == true }
        // Alone under its name, an older album is this one, reissued.
        return near.singleOrNull() ?: named.singleOrNull()?.takeIf { year == null || (it.year ?: return@takeIf false) <= year }
    }

    /** The albums [query] finds, in MusicBrainz' own search language, from [offset] on. */
    suspend fun searchGroups(query: String, limit: Int, offset: Int): List<JsonObject> =
        ask("/ws/2/release-group?fmt=json&limit=$limit&offset=$offset&query=${query.encoded()}", PATIENT_RETRIES)
            .let { it ?: throw IOException("question not understood") }
            .list("release-groups").filterIsInstance<JsonObject>()

    /** The pages about the album [groupId], by kind: "wikidata", "wikipedia". */
    suspend fun linksOf(groupId: String): Map<String, String> =
        ask("/ws/2/release-group/${groupId.encoded()}?inc=url-rels&fmt=json")?.list("relations").orEmpty()
            .filterIsInstance<JsonObject>()
            .mapNotNull { relation ->
                val type = relation.text("type") ?: return@mapNotNull null
                relation.obj("url")?.text("resource")?.let { type to it }
            }
            .toMap()

    private fun groupOf(group: JsonObject): ReleaseGroup? =
        group.text("id")?.let { ReleaseGroup(it, group.text("first-release-date")?.takeIf(String::isNotBlank)) }

    /** The editions of the album [groupId] by how many pictures people scanned of each, the most first. */
    suspend fun scannedEditions(groupId: String): List<String> =
        ask("/ws/2/release?release-group=${groupId.encoded()}&limit=100&fmt=json")?.list("releases").orEmpty()
            .filterIsInstance<JsonObject>()
            .mapNotNull { release ->
                val pictures = release.obj("cover-art-archive")?.text("count")?.toIntOrNull() ?: 0
                release.text("id")?.takeIf { pictures > 1 }?.let { it to pictures }
            }
            .sortedByDescending { it.second }
            .map { it.first }

    /** The editions of the album [groupId], each with its labels and whoever is written down as its owner. */
    suspend fun editionsWithOwners(groupId: String): List<JsonObject> =
        ask("/ws/2/release?release-group=${groupId.encoded()}&inc=labels+label-rels+artist-rels&limit=100&fmt=json")
            ?.list("releases").orEmpty().filterIsInstance<JsonObject>()

    /**
     * One question, at its turn. Null for "no such thing"; an [IOException]
     * when it could not be asked. Busy, which it often is for a moment, it is
     * asked again before giving up.
     */
    private suspend fun ask(path: String, retries: Int = MOST_RETRIES): JsonObject? = turn.withLock {
        var tries = 0
        while (true) {
            delay((askedAt + PACE_MS - System.currentTimeMillis()).coerceIn(0L, PACE_MS))
            try {
                return@withLock read(base + path)
            } catch (busy: Busy) {
                if (++tries > retries) throw busy
                delay(busyMs)
            } finally {
                askedAt = System.currentTimeMillis()
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    /** "Come back in a moment." */
    private class Busy : IOException("busy")

    /** Any JSON object on the web, under the app's name. Null for a 404, an [IOException] for anything else amiss. */
    suspend fun read(url: String): JsonObject? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).header("User-Agent", "SpaceMusic/${BuildConfig.VERSION_NAME} (Android)").build()
        Http.client.newCall(request).execute().use { response ->
            if (response.code == 404 || response.code == 400) return@withContext null
            if (response.code == 503) throw Busy()
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            runCatching { json.parseToJsonElement(response.body?.string().orEmpty()) as JsonObject }
                .getOrElse { throw IOException("not an answer") }
        }
    }

    fun String.encoded(): String = URLEncoder.encode(this, "UTF-8")

    /** Letters and digits alone, in lower case and without accents: what two spellings of one name share. */
    fun String.plain(): String = Normalizer.normalize(lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .replace("&", "and")
        .filter(Char::isLetterOrDigit)

    private fun String.quoted() = replace("\\", " ").replace("\"", " ")
}

internal fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
internal fun JsonObject.list(key: String): List<JsonElement> = (get(key) as? JsonArray).orEmpty()
