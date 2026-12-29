package com.spacemusic.data.albums

import android.content.Context
import com.spacemusic.data.TrackLog
import com.spacemusic.data.subsonic.SubsonicAlbum
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * What the listener writes about their albums, each note with its day.
 *
 * It is on this device alone and in its backups. Unlike all else kept here it
 * cannot be asked for again, so a file that will not read is set aside and
 * never written over.
 */
object CollectionDiary {

    @Serializable
    data class Note(
        val id: String,
        val albumId: String,
        /** What finds the album again once the server has numbered it anew: see [AlbumNames.exactKey]. */
        val albumKey: String,
        val album: String,
        val artist: String,
        val text: String,
        /** One to five, or null for a note without. */
        val rating: Int? = null,
        /** When it was first written, in milliseconds. */
        val at: Long,
        val editedAt: Long = at,
    ) {
        val day: LocalDate get() = java.time.Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate()

        fun isAbout(id: String, key: String?): Boolean = albumId == id || albumKey == key
    }

    /** A day of the diary: what was written on it, and the albums that came in. */
    data class Day(val date: LocalDate, val notes: List<Note>, val arrivals: List<SubsonicAlbum>)

    private const val TAG = "SpaceMusic"
    private val json = Json { ignoreUnknownKeys = true }
    private val list = ListSerializer(Note.serializer())
    private val writing = Mutex()
    private var file: File? = null
    private val _notes = MutableStateFlow<List<Note>>(emptyList())

    /** The latest first. */
    val notes: StateFlow<List<Note>> = _notes.asStateFlow()

    fun init(context: Context) = open(File(context.filesDir, "collection-diary.json"))

    internal fun open(from: File) {
        file = from
        _notes.value = try {
            if (from.exists()) json.decodeFromString(list, from.readText()).sortedByDescending { it.at } else emptyList()
        } catch (failure: Exception) {
            TrackLog.w(TAG, "diary unreadable, set aside: ${failure.message}")
            from.renameTo(File(from.parentFile, "${from.name}.${System.currentTimeMillis()}.bad"))
            emptyList()
        }
    }

    /** Writes a new note, or [id]'s anew. False when it could not be kept. */
    suspend fun write(album: SubsonicAlbum, text: String, rating: Int?, id: String? = null, now: Long = System.currentTimeMillis()): Boolean =
        change { notes ->
            val old = notes.firstOrNull { it.id == id }
            val note = old?.copy(text = text.trim(), rating = rating, editedAt = now) ?: Note(
                id = UUID.randomUUID().toString(),
                albumId = album.id,
                albumKey = AlbumNames.exactKey(album),
                album = album.name,
                artist = album.artist,
                text = text.trim(),
                rating = rating,
                at = now,
            )
            notes.filter { it.id != note.id } + note
        }

    suspend fun delete(id: String): Boolean = change { notes -> notes.filter { it.id != id } }

    /** A backup's notes in among these: of one note in both, the later wording. None here is lost to an older copy. */
    suspend fun merge(others: List<Note>): Boolean = change { notes ->
        (notes + others).groupBy { it.id }.map { (_, same) -> same.maxBy { it.editedAt } }
    }

    private suspend fun change(change: (List<Note>) -> List<Note>): Boolean = writing.withLock {
        withContext(Dispatchers.IO) {
            val next = change(_notes.value).sortedByDescending { it.at }
            try {
                val target = file ?: throw IOException("no place for it")
                val pending = File(target.parentFile, "${target.name}.tmp")
                pending.writeText(json.encodeToString(list, next))
                if (!pending.renameTo(target)) throw IOException("could not replace ${target.name}")
                _notes.value = next
                true
            } catch (failure: IOException) {
                TrackLog.w(TAG, "diary not kept: ${failure.message}")
                false
            }
        }
    }

    /** The diary's days, the latest first. */
    fun days(notes: List<Note>, albums: List<SubsonicAlbum>): List<Day> {
        val written = notes.groupBy { it.day }
        val came = albums.mapNotNull { album -> album.created?.arrivedOn()?.let { it to album } }.groupBy({ it.first }, { it.second })
        return (written.keys + came.keys).sortedDescending().map { Day(it, written[it].orEmpty(), came[it].orEmpty()) }
    }

    private fun String.arrivedOn(): LocalDate? =
        runCatching { OffsetDateTime.parse(this).atZoneSameInstant(ZoneId.systemDefault()).toLocalDate() }.getOrNull()
            ?: runCatching { LocalDate.parse(take(10)) }.getOrNull()
}
