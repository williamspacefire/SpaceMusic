package com.spacemusic.data.scrobbling

import android.content.Context
import android.content.SharedPreferences
import com.spacemusic.data.DebugLog as Log
import com.spacemusic.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Which plays are already counted, and when each one was.
 *
 * Every song played here reaches Last.fm too: the listener's own server sends
 * it there. An import that took the account's history at its word would
 * therefore count each of them twice. The listening record can't tell them
 * apart by itself — it keeps totals per day — so this keeps the times: a row
 * for each track listened to in this app, and one for each listen an import has
 * already dealt with. A track skipped past has none: nobody was told of it.
 *
 * Rows are kept for [KEEP_DAYS]. Anything older, and anything from before
 * [since], is compared with the listening record's own days instead; see
 * [ListenFilter].
 */
object PlayLedger {

    /**
     * One counted play. [from] is empty for one made in this app, else the
     * service it was read from; [claimed] marks a listen of that service that
     * turned out to be counted already, and so was not brought in.
     */
    @Serializable
    data class Row(
        val at: Long,
        val artist: String,
        val title: String,
        val start: Long = at,
        val from: String = "",
        val claimed: Boolean = false,
    )

    private const val TAG = "PlayLedger"
    private const val KEEP_DAYS = 60L
    private const val DAY_MS = 24 * 60 * 60 * 1000L
    private const val KEY_SINCE = "since"
    private const val KEY_THROUGH = "through:"
    private const val KEY_CHECKED = "checked:"
    private const val KEY_REREAD = "listenbrainz_reread"

    /** The most a play is said to have lasted; a track left paused overnight is not one long play. */
    private const val LONGEST_PLAY_MS = 30 * 60 * 1000L

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    private lateinit var prefs: SharedPreferences
    private lateinit var file: File
    private var held: MutableList<Row>? = null
    private var playing: Pair<String, Long>? = null

    fun init(context: Context) {
        open(
            context.getSharedPreferences("spacemusic_play_ledger", Context.MODE_PRIVATE),
            File(context.filesDir, "scrobble-history"),
        )
    }

    @Synchronized
    internal fun open(preferences: SharedPreferences, directory: File) {
        prefs = preferences
        file = File(directory.apply { mkdirs() }, "plays.jsonl")
        held = null
        if (since() == 0L) prefs.edit().putLong(KEY_SINCE, System.currentTimeMillis()).apply()
        // 1.3.0 took ListenBrainz for read to the end after its oldest page.
        if (!prefs.getBoolean(KEY_REREAD, false)) {
            prefs.edit().remove(KEY_THROUGH + ScrobbleHistoryImporter.LISTENBRAINZ).putBoolean(KEY_REREAD, true).apply()
        }
    }

    private val ready: Boolean get() = this::file.isInitialized

    /** From when on every play made here has a row. */
    fun since(): Long = maxOf(
        prefs.getLong(KEY_SINCE, 0L),
        if (prefs.contains(KEY_SINCE)) System.currentTimeMillis() - KEEP_DAYS * DAY_MS else 0L,
    )

    /** How far [service]'s history has been read, or 0 when it never was. */
    fun through(service: String): Long = prefs.getLong(KEY_THROUGH + service, 0L)

    fun readThrough(service: String, at: Long) = prefs.edit().putLong(KEY_THROUGH + service, at).apply()

    /** When [service] was last read to the end. */
    fun checkedAt(service: String): Long = prefs.getLong(KEY_CHECKED + service, 0L)

    fun checked(service: String) = prefs.edit().putLong(KEY_CHECKED + service, System.currentTimeMillis()).apply()

    /** [song] became the one playing. Main thread, like the player that says so. */
    fun onPlaying(song: Song) {
        playing = song.videoId to System.currentTimeMillis()
    }

    /** [song] gave way to another, having been listened to. */
    fun onStopped(song: Song) {
        if (!ready || song.title.isBlank()) return
        val now = System.currentTimeMillis()
        val began = playing?.takeIf { it.first == song.videoId }?.second ?: now
        playing = null
        val row = Row(now, song.artist, song.title, start = began.coerceIn(now - LONGEST_PLAY_MS, now))
        scope.launch { add(listOf(row)) }
    }

    @Synchronized
    fun rows(): List<Row> = held().toList()

    /** Files [rows], leaving out any too old to be asked for again. */
    @Synchronized
    fun add(rows: List<Row>) {
        val oldest = System.currentTimeMillis() - KEEP_DAYS * DAY_MS
        val kept = rows.filter { it.at >= oldest }
        if (!ready || kept.isEmpty()) return
        held() += kept
        runCatching {
            file.appendText(kept.joinToString("") { json.encodeToString(Row.serializer(), it) + "\n" })
        }.onFailure { Log.w(TAG, "a play could not be written down: ${it.message}") }
    }

    /**
     * Forgets the times, for a listening record that has just been replaced by
     * another: from here on only its own days say what it holds, and every
     * history is read again from the start against them.
     */
    @Synchronized
    fun restart() {
        if (!ready) return
        held = mutableListOf()
        file.delete()
        prefs.edit().clear().putLong(KEY_SINCE, System.currentTimeMillis()).apply()
    }

    private fun held(): MutableList<Row> = held ?: load().also { held = it }

    private fun load(): MutableList<Row> {
        if (!ready || !file.exists()) return mutableListOf()
        val oldest = System.currentTimeMillis() - KEEP_DAYS * DAY_MS
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        val rows = lines
            .mapNotNull { line -> runCatching { json.decodeFromString(Row.serializer(), line) }.getOrNull() }
            .filterTo(mutableListOf()) { it.at >= oldest }
        // Read once a launch, which is often enough to drop what has aged out.
        if (rows.size < lines.size) runCatching {
            val aside = File(file.path + ".tmp")
            aside.writeText(rows.joinToString("") { json.encodeToString(Row.serializer(), it) + "\n" })
            if (!aside.renameTo(file)) aside.delete()
        }
        return rows
    }
}
