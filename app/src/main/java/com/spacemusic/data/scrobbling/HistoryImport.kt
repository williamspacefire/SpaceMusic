package com.spacemusic.data.scrobbling

import android.app.Application
import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.spacemusic.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * Keeps the Replay up with what is played in other apps, through the
 * scrobbling accounts that hear of it: ListenBrainz, and Last.fm for a build
 * whose API key it still answers.
 *
 * Every [PERIOD_HOURS], and when the app is opened after more than
 * [CATCH_UP_MILLIS] without a look, [ScrobbleHistoryImporter] reads what each
 * account gained since the last time. The first look brings three years and
 * can outlast the ten minutes a worker is given; the import files as it goes,
 * so the next one takes over where that stopped.
 */
object HistoryImport {

    // Named when Last.fm was the only one, and kept: phones have work under them.
    private const val PERIODIC_WORK = "lastfm-import"
    private const val ONE_OFF_WORK = "lastfm-import-now"
    private const val PERIOD_HOURS = 6L
    private const val CATCH_UP_MILLIS = 60L * 60 * 1000

    private val listenBrainz: Boolean
        get() = AppSettings.listenBrainzAutoImport.value && AppSettings.listenBrainzEnabled.value &&
            AppSettings.listenBrainzToken.value.isNotBlank()

    private val lastFm: Boolean
        get() = AppSettings.lastfmAutoImport.value && AppSettings.lastfmEnabled.value &&
            AppSettings.lastfmSessionKey.value.isNotBlank()

    /** The accounts to look at unasked. */
    internal fun services(): Set<String> = buildSet {
        if (listenBrainz) add(ScrobbleHistoryImporter.LISTENBRAINZ)
        if (lastFm) add(ScrobbleHistoryImporter.LAST_FM)
    }

    /** Looks at each of them. One that fails leaves the others their turn. */
    internal suspend fun run() {
        val services = services()
        if (ScrobbleHistoryImporter.LISTENBRAINZ in services) ScrobbleHistoryImporter.importListenBrainz(quietly = true)
        if (ScrobbleHistoryImporter.LAST_FM in services) ScrobbleHistoryImporter.importLastFm(quietly = true)
    }

    /** Follows the settings. With nothing to look at, it never touches WorkManager, which is only started when needed. */
    fun init(app: Application) {
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            var were: Set<String>? = null
            merge(
                AppSettings.listenBrainzAutoImport, AppSettings.listenBrainzEnabled, AppSettings.listenBrainzToken,
                AppSettings.lastfmAutoImport, AppSettings.lastfmEnabled, AppSettings.lastfmSessionKey,
            )
                .map { services() }
                .distinctUntilChanged()
                .collect { services ->
                    val before = were
                    if (services.isNotEmpty()) {
                        schedule(app)
                        if (before != null && (services - before).isNotEmpty()) now(app)
                    } else if (before != null) {
                        cancel(app)
                    }
                    were = services
                }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                val now = System.currentTimeMillis()
                if (services().any { now - PlayLedger.checkedAt(it) >= CATCH_UP_MILLIS }) now(app)
            }
        })
    }

    private fun schedule(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<LastFmImportWorker>(PERIOD_HOURS, TimeUnit.HOURS)
                .setConstraints(online()).build(),
        )
    }

    /** One look now; one already on its way is left to it. */
    private fun now(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            ONE_OFF_WORK,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<LastFmImportWorker>().setConstraints(online()).build(),
        )
    }

    private fun cancel(context: Context) {
        WorkManager.getInstance(context).run {
            cancelUniqueWork(PERIODIC_WORK)
            cancelUniqueWork(ONE_OFF_WORK)
        }
    }

    private fun online() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
}

/** Looks at every account, whatever its name says: work already scheduled on phones asks for it by that. */
class LastFmImportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        HistoryImport.run()
        // A look that failed is made up for by the next, never retried in a hurry.
        return Result.success()
    }
}
