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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * Keeps the Replay up with what is played in other apps, through Last.fm.
 *
 * Every [PERIOD_HOURS], and when the app is opened after more than
 * [CATCH_UP_MILLIS] without a look, [ScrobbleHistoryImporter] reads what the
 * account gained since the last time. The first look brings three years and
 * can outlast the ten minutes a worker is given; the import files as it goes,
 * so the next one takes over where that stopped.
 */
object LastFmImport {

    private const val PERIODIC_WORK = "lastfm-import"
    private const val ONE_OFF_WORK = "lastfm-import-now"
    private const val PERIOD_HOURS = 6L
    private const val CATCH_UP_MILLIS = 60L * 60 * 1000

    internal val enabled: Boolean
        get() = AppSettings.lastfmAutoImport.value && AppSettings.lastfmEnabled.value &&
            AppSettings.lastfmSessionKey.value.isNotBlank()

    /** Follows the settings. Off, it never touches WorkManager, which is only started when needed. */
    fun init(app: Application) {
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            var was: Boolean? = null
            combine(AppSettings.lastfmAutoImport, AppSettings.lastfmEnabled, AppSettings.lastfmSessionKey) { _, _, _ -> enabled }
                .distinctUntilChanged()
                .collect { on ->
                    if (on) {
                        schedule(app)
                        if (was == false) now(app)
                    } else if (was != null) {
                        cancel(app)
                    }
                    was = on
                }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                val stale = System.currentTimeMillis() - PlayLedger.checkedAt(ScrobbleHistoryImporter.LAST_FM)
                if (enabled && stale >= CATCH_UP_MILLIS) now(app)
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

    internal fun cancel(context: Context) {
        WorkManager.getInstance(context).run {
            cancelUniqueWork(PERIODIC_WORK)
            cancelUniqueWork(ONE_OFF_WORK)
        }
    }

    private fun online() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
}

class LastFmImportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (LastFmImport.enabled) ScrobbleHistoryImporter.importLastFm(quietly = true)
        // A look that failed is made up for by the next, never retried in a hurry.
        return Result.success()
    }
}
