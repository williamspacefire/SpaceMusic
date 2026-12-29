package com.spacemusic.data.albums

import android.content.Context
import com.spacemusic.data.TrackLog
import com.spacemusic.data.navidrome.NavidromeException
import com.spacemusic.data.navidrome.NavidromePerson
import com.spacemusic.data.smartplaylist.SmartPlaylists
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * The library by who made it: everybody who produced, wrote or played, and
 * what each of them did.
 *
 * Navidrome keeps this itself, by the files' own tags, and answers it for the
 * whole library in one question. What it answered is kept for when it cannot
 * be reached.
 */
object CreditIndex {

    @Serializable
    data class Person(val id: String, val name: String, val songs: Int, val albums: Int)

    /** The ids of the albums somebody did [role] on. */
    @Serializable
    data class Work(val role: String, val albumIds: List<String>)

    sealed interface Answer<out T> {
        data class Found<T>(val value: T) : Answer<T>

        /** The server is of a kind that does not keep credits. */
        data object NotKept : Answer<Nothing>
        data object Unreachable : Answer<Nothing>
    }

    private const val TAG = "SpaceMusic"
    private const val MOST_PEOPLE = 1_000
    private val json = Json { ignoreUnknownKeys = true }
    private var folder: File? = null

    fun init(context: Context) {
        folder = File(context.filesDir, "credits")
    }

    /** Whoever did [role], those on the most songs first. */
    suspend fun people(role: String): Answer<List<Person>> = kept("role-$role", ListSerializer(Person.serializer())) { server ->
        listed(server.people(role, MOST_PEOPLE), role)
    }

    internal fun listed(rows: List<NavidromePerson>, role: String): List<Person> = rows
        .filter { it.name.isNotBlank() && !it.name.startsWith("[Unknown") }
        .map { row -> row.stats?.get(role).let { Person(row.id, row.name, it?.songCount ?: 0, it?.albumCount ?: 0) } }
        .sortedWith(compareByDescending<Person> { it.songs }.thenBy { it.name.lowercase() })

    /** Everything [personId] did, by role. */
    suspend fun works(personId: String): Answer<List<Work>> = kept("person-$personId", ListSerializer(Work.serializer())) { server ->
        val roles = server.person(personId)?.stats.orEmpty().keys
        coroutineScope {
            CreditSheet.ROLES.filter { it in roles }
                .map { role -> async { Work(role, server.albumsBy(role, personId).map { it.id }) } }
                .awaitAll().filter { it.albumIds.isNotEmpty() }
        }
    }

    /** The library's rows for [ids], the newest first. */
    suspend fun albums(ids: List<String>): List<SubsonicAlbum> = withContext(Dispatchers.Default) {
        SubsonicLibraryCache.ensureLoaded()
        val wanted = ids.toHashSet()
        SubsonicLibraryCache.cachedAlbums().filter { it.id in wanted }.sortedByDescending { it.year ?: 0 }
    }

    private suspend fun <T> kept(name: String, serializer: KSerializer<T>, ask: suspend (com.spacemusic.data.navidrome.NavidromeClient) -> T): Answer<T> =
        withContext(Dispatchers.IO) {
            // Each server its own: they number people alike and not the same.
            val source = SubsonicRepository.activeSource()?.config?.id.orEmpty()
            val file = folder?.let { File(it, "$source-$name.json".replace(Regex("[^A-Za-z0-9._-]"), "_")) }
            fun before(): Answer<T>? = runCatching { Answer.Found(json.decodeFromString(serializer, file!!.readText())) }.getOrNull()
            try {
                val server = SmartPlaylists.nativeClient() ?: return@withContext before() ?: Answer.NotKept
                val found = ask(server)
                runCatching {
                    file?.parentFile?.mkdirs()
                    file?.writeText(json.encodeToString(serializer, found))
                }
                Answer.Found(found)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                TrackLog.d(TAG, "credits not read: ${failure.message}")
                before() ?: if (failure is NavidromeException && !failure.isTransient) Answer.NotKept else Answer.Unreachable
            }
        }
}
