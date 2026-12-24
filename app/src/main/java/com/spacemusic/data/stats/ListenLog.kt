package com.spacemusic.data.stats

import android.content.Context
import com.spacemusic.data.DebugLog as Log
import com.spacemusic.data.model.Song
import com.spacemusic.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * When each track was put on, how much of it was heard, whether it was
 * skipped, and what else the listener did that says how they like it: the
 * lyrics read, the parts gone back to, and the [Sign]s.
 *
 * [ListeningStats] keeps totals, which say what was played in a month and not
 * that it was always on a Friday night. The hour, the day of the week and the
 * rest are what the suggestions are read from; see
 * [Habits][com.spacemusic.data.subsonic.Habits]. It stays on the device, and
 * leaves it only in a backup file the listener exports.
 */
object ListenLog {

    /** Something done to a track that says what the listener thinks of it. */
    enum class Sign {
        /** Picked by hand, out of a list or a search. */
        CHOSEN,

        /** Put in the queue, or a radio started from it. */
        QUEUED,
        PLAYLIST,
        DOWNLOADED,
        SHARED,

        /** Its artist or its album looked up. */
        EXPLORED,

        /** Taken out of the queue. */
        REMOVED,
    }

    /**
     * One track put on, or with [sign] something done to one. [at] is when, in epoch millis, [ms] how much of its
     * [length] was heard; both are 0 for a listen another app's history told of.
     */
    @Serializable
    data class Row(
        val at: Long,
        val id: String,
        val ms: Long = 0L,
        val length: Long = 0L,
        val skipped: Boolean = false,
        val watched: Long = 0L,
        val read: Long = 0L,
        val again: Int = 0,
        val louder: Boolean = false,
        val sign: Sign? = null,
    )

    private const val TAG = "ListenLog"

    /** A year and a month, so that this time last year is still on it. */
    private const val KEEP_MS = 400L * 24 * 60 * 60 * 1000
    private const val KEEP_ROWS = 20_000

    /** Two listens of one track this close together are one, told of twice. */
    private const val SAME_MS = 10 * 60 * 1000L

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var file: File? = null
    private var held: MutableList<Row>? = null

    /** The track last left, for telling a skip from a step back. */
    @Volatile private var before: String? = null

    fun init(context: Context) = open(File(context.filesDir, "listen-log"))

    @Synchronized
    internal fun open(directory: File) {
        file = File(directory.apply { mkdirs() }, "listens.jsonl")
        held = null
    }

    /**
     * [song] gave way to another. [played] is whether it was listened to,
     * by the measure the server is told by; left before that, it was skipped —
     * unless [next] is the track before it, which the listener went back to.
     * That turns nothing down, and says they wanted the other one again.
     */
    fun onStopped(song: Song, heard: ListeningRecorder.Heard, played: Boolean, next: Song? = null) {
        val wentBack = !played && next != null && next.videoId == before && next.videoId != song.videoId
        before = song.videoId
        if (song.videoId.isBlank() || !AppSettings.learnFromUse.value) return
        if (wentBack) return onSign(next, Sign.CHOSEN)
        val at = heard.since.takeIf { it > 0L } ?: System.currentTimeMillis()
        val row = Row(at, song.videoId, heard.ms, heard.length, !played, heard.watched, heard.read, heard.again, heard.louder)
        scope.launch { add(listOf(row)) }
    }

    /** The listener did [sign] to [song]. */
    fun onSign(song: Song, sign: Sign) {
        if (song.videoId.isBlank() || !AppSettings.learnFromUse.value) return
        val row = Row(System.currentTimeMillis(), song.videoId, sign = sign)
        scope.launch { add(listOf(row)) }
    }

    /** Puts [rows] in the place of everything held: a backup's, or none to forget it all. */
    @Synchronized
    fun replaceAll(rows: List<Row>) {
        runCatching { file?.delete() }
        held = null
        add(rows)
    }

    /** Every row, the oldest first but for what an import brought in late. */
    @Synchronized
    fun rows(): List<Row> = held().toList()

    @Synchronized
    fun add(rows: List<Row>) {
        val target = file ?: return
        if (rows.isEmpty()) return
        held() += rows
        runCatching {
            target.appendText(rows.joinToString("") { json.encodeToString(Row.serializer(), it) + "\n" })
        }.onFailure { Log.w(TAG, "a listen could not be written down: ${it.message}") }
    }

    /** Takes in listens a scrobbling account remembers, but for those already here. */
    @Synchronized
    fun addPast(rows: List<Row>) {
        val oldest = System.currentTimeMillis() - KEEP_MS
        val known = held().filter { it.sign == null }.groupBy({ it.id }, { it.at }).mapValuesTo(HashMap()) { it.value.toMutableList() }
        add(
            rows.filter { row ->
                val times = known.getOrPut(row.id) { mutableListOf() }
                (row.at >= oldest && times.none { kotlin.math.abs(it - row.at) <= SAME_MS }).also { if (it) times += row.at }
            },
        )
    }

    private fun held(): MutableList<Row> = held ?: load().also { held = it }

    private fun load(): MutableList<Row> {
        val source = file?.takeIf { it.exists() } ?: return mutableListOf()
        val oldest = System.currentTimeMillis() - KEEP_MS
        val lines = runCatching { source.readLines() }.getOrDefault(emptyList())
        val rows = lines
            .mapNotNull { line -> runCatching { json.decodeFromString(Row.serializer(), line) }.getOrNull() }
            .filter { it.at >= oldest }
            .sortedBy { it.at }
            .takeLast(KEEP_ROWS)
            .toMutableList()
        // Read once a launch, which is often enough to drop what has aged out.
        if (rows.size < lines.size) runCatching {
            val aside = File(source.path + ".tmp")
            aside.writeText(rows.joinToString("") { json.encodeToString(Row.serializer(), it) + "\n" })
            if (!aside.renameTo(source)) aside.delete()
        }
        return rows
    }
}
