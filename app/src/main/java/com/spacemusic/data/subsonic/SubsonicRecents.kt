package com.spacemusic.data.subsonic

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * The library tracks played most recently, newest first: what this app's
 * player heard, and what the server says every other app on the account did.
 *
 * The player's own notes come first to hand and need no server. The rest is
 * [ServerPlays], the server's per-track accounting; the two are put together
 * by when each track was last played, so an album heard in the browser an
 * hour ago stands above what this phone played yesterday.
 *
 * Ids only: each row is read back from the library when a list is built, so
 * a retagged or removed track is described as it now is, or left out.
 */
object SubsonicRecents {

    private const val PREFS = "spacemusic_subsonic_recents"
    /** The notes as they were kept before they were dated: ids alone, newest first. */
    private const val KEY_UNDATED = "recent"
    private const val KEY_NOTES = "notes"
    private const val KEY_PASSED = "passed"
    private const val LIMIT = 40
    private const val PASSED_LIMIT = 200

    /** One play heard by this app. [at] is 0 for one noted before plays were dated. */
    @Serializable
    data class Note(val id: String, val at: Long = 0L)

    private lateinit var prefs: SharedPreferences
    private val json = Json { ignoreUnknownKeys = true }
    private val notesSerializer = ListSerializer(Note.serializer())
    private val passedSerializer = MapSerializer(String.serializer(), Long.serializer())

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    /**
     * Bumped on every note, so a listener reading Home can tell the shelf it
     * was built from is stale — the same role the playback tracker's counter
     * plays for the YouTube history, and the same courtesy: the page is
     * refetched when next opened, not under whoever is reading it.
     */
    private val _changed = MutableStateFlow(0)
    val changed: StateFlow<Int> = _changed.asStateFlow()

    /** Puts [videoId] at the head of the list, and nowhere else in it. */
    @Synchronized
    fun note(videoId: String, at: Long = System.currentTimeMillis()) {
        if (!::prefs.isInitialized) return
        write(notes = (listOf(Note(videoId, at)) + notes().filterNot { it.id == videoId }).take(LIMIT))
        _changed.value += 1
    }

    /**
     * Takes [videoId] back out of the record — a play withdrawn. The server
     * still has it, so its date is passed over too, until a later play.
     */
    @Synchronized
    fun remove(videoId: String) {
        if (!::prefs.isInitialized) return
        write(notes = notes().filterNot { it.id == videoId }, passed = passed() + (videoId to System.currentTimeMillis()))
        _changed.value += 1
    }

    /** The tracks played last, on [serverKey]'s account or by this app, the latest play first. */
    @Synchronized
    fun ids(serverKey: String?, limit: Int = LIMIT): List<String> = merged(
        notes = notes(),
        server = serverKey?.let { key ->
            ServerPlays.latest(key).asSequence().map { Note(SubsonicSongs.packedId(key, it.id), it.at) }
        }.orEmpty(),
        passed = passed(),
        limit = limit,
    )

    private fun notes(): List<Note> {
        if (!::prefs.isInitialized) return emptyList()
        return read(KEY_NOTES, notesSerializer)
            ?: read(KEY_UNDATED, ListSerializer(String.serializer()))?.filterNot { it.isBlank() }?.map { Note(it) }
            ?: emptyList()
    }

    private fun passed(): Map<String, Long> = read(KEY_PASSED, passedSerializer).orEmpty()

    private fun <T> read(key: String, serializer: KSerializer<T>): T? {
        if (!::prefs.isInitialized) return null
        return prefs.getString(key, null)?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() }
    }

    private fun write(notes: List<Note>? = null, passed: Map<String, Long>? = null) {
        prefs.edit().apply {
            notes?.let { putString(KEY_NOTES, json.encodeToString(notesSerializer, it)).remove(KEY_UNDATED) }
            passed?.let { all ->
                val kept = all.entries.sortedByDescending { it.value }.take(PASSED_LIMIT).associate { it.key to it.value }
                putString(KEY_PASSED, json.encodeToString(passedSerializer, kept))
            }
        }.apply()
    }

    /**
     * The two records as one, each track once at its latest play. [server]
     * comes latest first, and is read only as far as [limit] needs. A note
     * that carries no date follows everything that does, in its own order.
     */
    internal fun merged(
        notes: List<Note>,
        server: Sequence<Note>,
        passed: Map<String, Long>,
        limit: Int,
    ): List<String> {
        val elsewhere = server.filter { it.at > (passed[it.id] ?: Long.MIN_VALUE) + CLOCK_SLACK_MS }.take(limit)
        return (notes.asSequence() + elsewhere)
            .sortedByDescending { it.at }
            .map { it.id }
            .distinct()
            .take(limit)
            .toList()
    }

    /** What a date loses on its way through the server's database. */
    private const val CLOCK_SLACK_MS = 2_000L
}
