package com.spacemusic.data.subsonic

import android.content.Context
import com.spacemusic.data.TrackLog
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap

/**
 * What the server says this account has played: every track, how often, and
 * when last — whichever app played it.
 *
 * The synced library carries the same numbers, but as they stood when each
 * album was last read, and a sync skips the albums that didn't change. This
 * is the part that moves with every play, kept beside it: small enough to ask
 * for each time Home is shown, and still there when the server isn't.
 */
object ServerPlays {

    private const val TAG = "ServerPlays"

    /** One track's accounting. [at] is its last play, in epoch millis. */
    @Serializable
    data class Play(val id: String, val count: Long, val at: Long)

    @Serializable
    private data class Stored(val server: String = "", val plays: List<Play> = emptyList())

    private var file: File? = null
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile private var server = ""
    @Volatile private var byId: Map<String, Play> = emptyMap()

    /** Every play, the latest first. */
    @Volatile private var ordered: List<Play> = emptyList()

    fun init(context: Context) = open(File(context.filesDir, "subsonic-library"))

    internal fun open(directory: File) {
        val at = File(directory.apply { mkdirs() }, "plays.json")
        file = at
        val stored = runCatching { json.decodeFromString(Stored.serializer(), at.readText()) }.getOrNull() ?: Stored()
        server = stored.server
        publish(stored.plays)
    }

    /** The plays of [serverKey]'s account, the latest first. Another server's are no answer. */
    fun latest(serverKey: String): List<Play> = if (serverKey == server) ordered else emptyList()

    fun of(trackId: String): Play? = byId[trackId]

    /** The count to show or rank [song] by: whichever of the two copies has seen more. */
    fun countOf(song: SubsonicSong): Long = maxOf(song.playCount ?: 0L, byId[song.id]?.count ?: 0L)

    /** When [song] was last played, in epoch millis, or 0 for never. */
    fun lastPlayOf(song: SubsonicSong): Long = maxOf(millisOf(song.played) ?: 0L, byId[song.id]?.at ?: 0L)

    /**
     * Takes in what the server answered. Whether the running order moved is
     * the answer — what tells a list drawn from it to be drawn again.
     */
    @Synchronized
    fun store(serverKey: String, plays: List<Play>): Boolean {
        val before = latest(serverKey)
        val merged = (if (serverKey == server) byId else emptyMap()) + plays.associateBy { it.id }
        if (serverKey == server && merged == byId) return false
        server = serverKey
        publish(merged.values)
        runCatching {
            file?.let { target ->
                val part = File(target.path + ".part")
                part.writeText(json.encodeToString(Stored.serializer(), Stored(serverKey, ordered)))
                part.renameTo(target)
            }
        }.onFailure { TrackLog.w(TAG, "plays not written: ${it.message}") }
        return before.take(ORDER_WATCHED).map { it.id } != ordered.take(ORDER_WATCHED).map { it.id }
    }

    private fun publish(plays: Collection<Play>) {
        byId = plays.associateBy { it.id }
        ordered = plays.sortedByDescending { it.at }
    }

    /** An API date as epoch millis; servers write them in UTC or in their own offset. */
    fun millisOf(date: String?): Long? {
        if (date.isNullOrBlank()) return null
        read[date]?.let { return it }
        val at = runCatching { Instant.parse(date).toEpochMilli() }
            .recoverCatching { OffsetDateTime.parse(date).toInstant().toEpochMilli() }
            .getOrNull() ?: return null
        if (read.size >= DATES_KEPT) read.clear()
        read[date] = at
        return at
    }

    /** Dates already read. Sorting the library by its last plays asks for each many times over. */
    private val read = ConcurrentHashMap<String, Long>()
    private const val DATES_KEPT = 20_000

    /** How far down the running order a change is worth redrawing a list for. */
    private const val ORDER_WATCHED = 40
}
