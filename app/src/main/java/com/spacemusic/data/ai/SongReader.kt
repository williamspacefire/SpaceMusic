package com.spacemusic.data.ai

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.google.ai.edge.litertlm.InputData
import com.spacemusic.data.TrackLog
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.subsonic.Reading as SubsonicReading
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.data.subsonic.SubsonicSong
import com.spacemusic.data.subsonic.ServerPlays
import com.spacemusic.data.subsonic.Suggestions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * A small language model that reads the library, for those who download it.
 *
 * EmbeddingGemma 2 takes a line of text — a title, its artist, album, genre
 * and year — and answers with where it stands among all others, having read
 * enough to know that two bands play the same kind of music without their
 * tags saying so. The suggestions use that to pick, among what sounds right
 * to AudioMuse, what the listener is likeliest to play; see [SongVectors].
 *
 * It was chosen by trying it on a real listening history: which tracks were
 * going to be played for the first time in the weeks that followed. It told
 * them from the rest better than artists and genres do, where a chat model
 * fifteen times its size did no better than chance.
 *
 * A track is read once, and only the reading costs anything. The tracks that
 * matter most are read when the model arrives; the rest wait for the charger.
 * Nothing is sent anywhere.
 */
object SongReader {

    private const val TAG = "SongReader"
    private const val NAME = "embeddinggemma-2-text-270m.litertlm"
    const val BYTES = 164_626_432L

    /** What it takes up once it has run: the runtime keeps its own copy of the weights, laid out for the processor. */
    const val ON_DISK = 236_000_000L
    private const val SHA256 = "2d079ee2f6f066b1f368e8d7c819f55214eaef1d0513b312321901f30ab286fb"

    /** The very revision the figures above are of, so a new one upstream is not taken for it. */
    private const val URL = "https://huggingface.co/litert-community/embeddinggemma-2-text-270m-litert-lm/resolve/" +
        "9be6e8b90982095dc05c2bd162e4b954ee4dbac7/$NAME"

    sealed interface State {
        data object Unsupported : State
        data object Missing : State
        data class Downloading(val fraction: Float) : State
        data object Failed : State

        /** On the device, with [read] of the library's [all] tracks read. */
        data class Ready(val read: Int, val all: Int) : State
    }

    private val _state = MutableStateFlow<State>(State.Missing)
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var app: Context? = null
    private var directory: File? = null
    private var job: Job? = null
    private val reading = Mutex()
    private val held = HashMap<String, SongVectors>()

    /** How warm the system says the phone is, from [PowerManager.THERMAL_STATUS_NONE] up. */
    private val heat = MutableStateFlow(PowerManager.THERMAL_STATUS_NONE)
    private val _hot = MutableStateFlow(false)

    /** Whether reading waits for the phone to cool down. The system stops every ordinary job from the same point on. */
    val hot: StateFlow<Boolean> = _hot.asStateFlow()

    internal fun onHeat(status: Int) {
        heat.value = status
        _hot.value = status >= PowerManager.THERMAL_STATUS_MODERATE
    }

    /** The model, open. */
    internal interface Model : AutoCloseable {
        fun read(text: String): FloatArray
    }

    /** Opens the model at a path, with a directory for what its runtime keeps. Tests put their own here. */
    internal var opened: (File, File) -> Model = { at, cache ->
        val engine = EmbeddingEngine(EmbeddingEngineConfig(modelPath = at.path, backend = Backend.CPU(THREADS), cacheDir = cache.path))
        engine.initialize()
        object : Model {
            override fun read(text: String) = engine.computeEmbedding(listOf(InputData.Text(text))).embedding
            override fun close() = engine.close()
        }
    }

    fun install(context: Context) {
        app = context.applicationContext
        // It can be downloaded again, and is several times what a backup may hold.
        directory = File(context.noBackupFilesDir, "song-reader").apply { mkdirs() }
        _state.value = when {
            !supported(context) -> State.Unsupported
            present() -> State.Ready(0, 0)
            else -> State.Missing
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && _state.value !is State.Unsupported) {
            // Tells how it stands right away too.
            context.getSystemService(PowerManager::class.java)?.addThermalStatusListener(context.mainExecutor, ::onHeat)
        }
    }

    /** For tests: the model's directory, and nothing of the system's. */
    @Synchronized
    internal fun openIn(at: File) {
        directory = at
        held.clear()
    }

    /** The runtime is built for 64 bits, and the model wants some 250 MB to itself while it reads. */
    private fun supported(context: Context): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo).totalMem
        return Build.SUPPORTED_ABIS.firstOrNull() in setOf("arm64-v8a", "x86_64") && !manager.isLowRamDevice && memory >= LEAST_MEMORY
    }

    private val model: File? get() = directory?.let { File(it, NAME) }

    /** Only a copy that was checked is ever given this name. */
    private fun present(): Boolean = model?.length() == BYTES

    /** What was read of [server]'s tracks, or null when there is no model, or nothing yet. */
    @Synchronized
    fun vectors(server: String): SongVectors? = if (present()) store(server)?.takeIf { it.size > 0 } else null

    @Synchronized
    private fun store(server: String): SongVectors? = directory?.let { at ->
        held.getOrPut(server) { SongVectors(File(at, "read-${Integer.toHexString(server.hashCode())}.bin")) }
    }

    @Synchronized
    fun download() {
        if (job?.isActive == true || _state.value is State.Unsupported || present()) return
        _state.value = State.Downloading(0f)
        job = scope.launch {
            try {
                fetch()
                _state.value = State.Ready(0, 0)
                TrackLog.d(TAG, "model ready")
            } catch (e: CancellationException) {
                _state.value = State.Missing
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "model not downloaded: ${e.message}")
                _state.value = State.Failed
                return@launch
            }
            runCatching { read(FIRST) }.onFailure { TrackLog.w(TAG, "reading stopped: ${it.message}") }
            readLater()
        }
    }

    /** Removes the model and all it read. A download under way is given up. */
    @Synchronized
    fun delete() {
        job?.cancel()
        app?.let { context -> WorkManager.getInstance(context).run { listOf(WORK, WORK_BEFORE).forEach(::cancelUniqueWork) } }
        held.clear()
        directory?.listFiles()?.forEach { it.delete() }
        if (_state.value !is State.Unsupported) _state.value = State.Missing
    }

    private suspend fun fetch() {
        val target = model ?: throw IOException("not installed")
        CheckedDownload(URL, BYTES, SHA256).into(target) { read -> _state.value = State.Downloading(read.toFloat() / BYTES) }
    }

    /** What the model is given to read of [song]. */
    internal fun textOf(song: SubsonicSong): String = buildString {
        append("title: ").append(song.title.trim()).append(" | text: song by ").append(song.artist.orEmpty().trim())
        song.album?.trim()?.takeIf { it.isNotEmpty() }?.let { append(", album ").append(it) }
        song.genre?.trim()?.takeIf { it.isNotEmpty() }?.let { append(", genre ").append(it) }
        song.year?.takeIf { it > 0 }?.let { append(", ").append(it) }
    }

    /**
     * Reads up to [most] of the tracks not read yet, [inTurn], or until the
     * phone is [hot]. Returns whether there is more. One thread's worth of a
     * few cores at the lowest priority, so whatever is being done on the phone
     * goes first, and at half the pace once it gets warm.
     *
     * One at a time, and the next waits for its turn: a job the system stopped
     * is started again before the first has let go, and was once told there was
     * nothing to do. It was then done for good, with most of the library unread.
     */
    internal suspend fun read(most: Int): Boolean {
        if (!present()) return false
        val threads = Executors.newSingleThreadExecutor { work ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                work.run()
            }, TAG)
        }
        try {
            return reading.withLock { withContext(threads.asCoroutineDispatcher()) {
                SubsonicLibraryCache.ensureSongsLoaded()
                val server = SubsonicRepository.libraryKey() ?: return@withContext false
                val library = SubsonicLibraryCache.cachedSongs().filter(Suggestions::isASong)
                val store = store(server) ?: return@withContext false
                fun tell() {
                    if (present()) _state.value = State.Ready(library.count { store.has(it.id) }, library.size)
                }
                tell()
                val wanted = inTurn(library, justAdded() + Suggestions.named(), ServerPlays::lastPlayOf).filterNot { store.has(it.id, textOf(it)) }
                if (wanted.isEmpty()) return@withContext false
                val began = System.nanoTime()
                var done = 0
                if (hot.value) return@withContext true
                opened(model!!, directory!!).use { model ->
                    for (batch in wanted.take(most).chunked(BATCH)) {
                        if (hot.value) break
                        val started = System.nanoTime()
                        store.add(batch.map { song ->
                            coroutineContext.ensureActive()
                            val text = textOf(song)
                            Triple(song.id, text, model.read(text))
                        })
                        done += batch.size
                        tell()
                        if (heat.value >= PowerManager.THERMAL_STATUS_LIGHT) delay((System.nanoTime() - started) / 1_000_000)
                    }
                }
                TrackLog.d(TAG, "read $done tracks in ${(System.nanoTime() - began) / 1_000_000} ms, ${wanted.size - done} left")
                wanted.size > done
            } }
        } finally {
            threads.shutdown()
        }
    }

    /**
     * Reads for up to [time] ms, waiting while the phone is hot. Returns
     * whether there is more. The system stops a job after ten minutes, or once
     * the phone is hot, and starts it again later each time: one that ends by
     * itself before that leaves the rest to a new one, for which nothing
     * counts yet.
     */
    internal suspend fun round(time: Long): Boolean = withTimeoutOrNull(time) {
        do cooled() while (read(PER_JOB))
        false
    } ?: true

    /** Waits out the heat, and a little longer, or it would be back in no time. */
    private suspend fun cooled() {
        while (hot.value) {
            hot.first { !it }
            delay(COOLING_MS)
        }
    }

    /** The tracks of the albums Home looks through for what is new. */
    private fun justAdded(): List<String> = SubsonicLibraryCache.albumsAsListed("newest", SubsonicRepository.ADDED_AMONG)
        .flatMap { SubsonicLibraryCache.songsOfAlbum(it.id) }.map { it.id }

    /**
     * The order to read [library] in: the last tracks played, which the others
     * are held against, then what AudioMuse [named] around them, which is what
     * there is to choose from, and only then the rest, played ones first. With
     * years of plays ahead of the candidates it had no say for hours.
     */
    internal fun inTurn(library: List<SubsonicSong>, named: List<String>, lastPlay: (SubsonicSong) -> Long): List<SubsonicSong> {
        val byId = library.associateBy { it.id }
        val played = library.map { it to lastPlay(it) }.filter { it.second > 0L }.sortedByDescending { it.second }.map { it.first }
        return (played.take(SubsonicReading.LATELY) + named.mapNotNull(byId::get) + played + library).distinctBy { it.id }
    }

    /** The library is at hand: counts what is read of it, and sees to it that the rest will be. */
    fun onLibrary() {
        if (!present() || reading.isLocked) return
        scope.launch {
            val library = SubsonicLibraryCache.cachedSongs().filter(Suggestions::isASong)
            val store = SubsonicRepository.libraryKey()?.let(::store) ?: return@launch
            val read = library.count { store.has(it.id, textOf(it)) }
            if (present() && !reading.isLocked) _state.value = State.Ready(read, library.size)
            if (read < library.size) readLater()
        }
    }

    /** The listener changed when it may read: what waits is to wait for that. */
    fun onSchedule() {
        if (_state.value.let { it is State.Ready && it.read < it.all }) readLater(ExistingWorkPolicy.REPLACE)
    }

    /** Goes on reading, whatever is new included, the next time the phone charges, or at once if it may. */
    private fun readLater(policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        val context = app ?: return
        if (!present()) return
        val request = OneTimeWorkRequestBuilder<Reading>()
            .setConstraints(Constraints.Builder().setRequiresCharging(!AppSettings.readAnytime.value).setRequiresBatteryNotLow(true).build())
            // Every stop by the system counts as an attempt, and there are many
            // on the way: doubling, the wait would soon be hours.
            .setBackoffCriteria(BackoffPolicy.LINEAR, AGAIN_S, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).run {
            // Work outlives an update with the terms it was made on, and those
            // of 1.4.0 double the wait at every stop.
            cancelUniqueWork(WORK_BEFORE)
            enqueueUniqueWork(WORK, policy, request)
        }
    }

    class Reading(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result = try {
            if (round(ROUND_MS)) readLater(ExistingWorkPolicy.APPEND_OR_REPLACE)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.w(TAG, "reading stopped: ${e.message}")
            // Past that it is the next look at the library that starts it over.
            if (runAttemptCount < ATTEMPTS) Result.retry() else Result.failure()
        }
    }

    private const val WORK = "song-reading"
    private const val WORK_BEFORE = "song-reader"
    private const val LEAST_MEMORY = 5_000_000_000L
    private const val THREADS = 2
    private const val BATCH = 32
    private const val FIRST = 1_000
    private const val PER_JOB = 4_000
    private const val AGAIN_S = 30L
    private const val ROUND_MS = 9 * 60_000L
    private const val ATTEMPTS = 20
    private const val COOLING_MS = 60_000L
}
