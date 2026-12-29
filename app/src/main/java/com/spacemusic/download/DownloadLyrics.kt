package com.spacemusic.download

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.spacemusic.data.TrackLog
import com.spacemusic.data.lyrics.LyricsRepository
import com.spacemusic.data.lyrics.LyricsStore
import com.spacemusic.data.model.Song
import com.spacemusic.data.model.durationMillis
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicSongs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Sees that every downloaded song has its lyrics on the phone too.
 *
 * A song downloaded today brings them along ([LyricsTag] asks for them, and
 * [LyricsRepository] keeps whatever anyone is answered). This is for the rest:
 * those downloaded before lyrics were kept, and those whose services were
 * down that day. The same lookup as the player's, so the same choice — one
 * song at a time, over Wi-Fi, and only while the listener has lyrics on.
 */
internal object DownloadLyrics {

    private const val TAG = "DownloadLyrics"
    private const val WORK = "download-lyrics"

    /** Lets a launch, or a run of downloads landing one after another, get out of the way first. */
    private const val SETTLE_MS = 20_000L

    /** Between two songs: nine free services are asked for each. */
    private const val PACE_MS = 1_500L

    /** Short of the ten minutes the system gives a job. */
    private const val ROUND_MS = 8 * 60_000L

    /** Songs in a row nobody answered about, before it is taken for a bad connection. */
    private const val UNANSWERED_MOST = 4
    private const val AGAIN_MIN = 30L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** After [Downloads.init]: what is on the phone is read from its records. */
    fun init(context: Context) {
        val app = context.applicationContext
        LyricsStore.open(File(app.noBackupFilesDir, "lyrics")) { Downloads.saved.value.keys }
        scope.launch {
            // A round cut short by the app being closed is left waiting out
            // [AGAIN_MIN]; opening the app is reason enough to take it up now.
            var policy = ExistingWorkPolicy.REPLACE
            combine(Downloads.saved, AppSettings.syncedLyrics, AppSettings.lyricsSources) { saved, on, sources ->
                if (on && sources.isNotEmpty()) saved.keys else emptySet()
            }.distinctUntilChanged().collectLatest { ids ->
                if (ids.isEmpty()) return@collectLatest
                delay(SETTLE_MS)
                if (LyricsStore.missing(ids).isNotEmpty()) later(app, policy)
                policy = ExistingWorkPolicy.KEEP
            }
        }
    }

    private fun later(context: Context, policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<Fetching>()
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresBatteryNotLow(true).build(),
            )
            .setBackoffCriteria(BackoffPolicy.LINEAR, AGAIN_MIN, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, policy, request)
    }

    class Fetching(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result = when (fetch()) {
            Outcome.DONE -> Result.success()
            Outcome.MORE -> Result.success().also { later(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE) }
            Outcome.UNANSWERED -> Result.retry()
        }
    }

    private enum class Outcome { DONE, MORE, UNANSWERED }

    private suspend fun fetch(): Outcome {
        val until = System.currentTimeMillis() + ROUND_MS
        SubsonicLibraryCache.ensureSongsLoaded()
        val songs = Downloads.savedSongs().associateBy { it.videoId }
        val missing = LyricsStore.missing(songs.keys)
        TrackLog.d(TAG, "${missing.size} of ${songs.size} downloaded songs have no lyrics yet")
        var unanswered = 0
        for (id in missing) {
            // Switched off while this ran: a service no longer allowed is not asked.
            val sources = AppSettings.lyricsSources.value
            if (!AppSettings.syncedLyrics.value || sources.isEmpty()) return Outcome.DONE
            if (System.currentTimeMillis() > until) return Outcome.MORE
            val song = songs.getValue(id)
            val row = SubsonicSongs.parsePackedId(id)?.second?.let(SubsonicLibraryCache::songById)
            LyricsRepository.lyrics(
                videoId = id,
                title = song.title,
                artist = song.artist,
                durationMs = song.durationMillis().takeIf { it > 0L } ?: ((row?.duration ?: 0) * 1_000L),
                album = song.albumName ?: row?.album,
                sources = sources,
                order = AppSettings.lyricsSourceOrder.value,
                prioritizeSyllableSync = AppSettings.prioritizeSyllableSync.value,
            )
            unanswered = if (LyricsStore.missing(listOf(id)).isEmpty()) 0 else unanswered + 1
            if (unanswered >= UNANSWERED_MOST) return Outcome.UNANSWERED
            delay(PACE_MS)
        }
        return Outcome.DONE
    }
}
