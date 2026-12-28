package com.spacemusic.download

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.spacemusic.R
import com.spacemusic.data.DebugLog as Log
import com.spacemusic.data.YtMusicRepository
import com.spacemusic.data.model.Song
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.data.subsonic.SubsonicSongs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.TimeUnit

/**
 * Keeps the playlists downloaded whole in step with their online copies, while
 * [AppSettings.syncDownloadedPlaylists] is on, and the server's starred songs
 * downloaded, while [AppSettings.downloadLikedSongs] is.
 *
 * Liked songs are filed as one more downloaded collection, under
 * [Downloads.LIKED_COLLECTION_ID], so they read back on the Downloads page like
 * any other. What sets them apart is that the setting stands in for the tap:
 * the first check fetches the whole of the server's starred list without
 * asking, and a star made in the app — which lands in the library cache at
 * once — brings a quick look instead of waiting for the next scheduled check.
 * The list itself is read off the library cache, which the sync keeps fresh;
 * when the server can be asked directly it is.
 *
 * What is new is worked out fresh on every check and nothing about it is stored
 * until it has been dealt with. That is what makes a check safe to lose at any
 * point: Android stopping the job, the process dying or a page failing all leave
 * the remaining tracks new, and the next check simply finds them again.
 *
 * Only ever adds. A track the listener deleted is still named by its playlist's
 * record, so it does not come back; a track removed online keeps its file.
 */
object PlaylistSync {

    internal const val TAG = "SpaceMusic"
    private const val PERIODIC_WORK = "playlist_sync"
    private const val ONE_OFF_WORK = "playlist_sync_now"
    private const val LIKED_WORK = "liked_sync_soon"
    private const val PREFS = "spacemusic_playlist_sync"
    private const val KEY_LAST_CHECK = "last_complete_check"
    internal const val CHANNEL_ID = "playlist_updates"
    internal const val KEY_APPROVED = "approved"
    internal const val KEY_LIKED_ONLY = "liked_only"

    /** Android batches this with whatever else is waking the phone in the last [FLEX_HOURS]. */
    private const val PERIOD_HOURS = 12L
    private const val FLEX_HOURS = 4L

    /** How stale the last whole check may be when the app comes to the front. */
    private const val CATCH_UP_MILLIS = 6L * 60 * 60 * 1000

    /** The most one playlist may fetch without being asked; about 1.7 GB of lossless. */
    internal const val ASK_ABOVE = 50

    /**
     * How long after a star the quick look waits. Each star restarts it, so a
     * run of stars is one request rather than one each, and the cache has
     * settled by the time the list is read.
     */
    private const val LIKED_SETTLE_SECONDS = 20L

    /** Between requests for pages and for playlists: none of this is in a hurry. */
    private const val PAUSE_MILLIS = 400L

    /** Tracks fetched per record update in a large fill. */
    private const val DOWNLOAD_CHUNK = 50

    /** One check at a time, however many of the triggers fire together. */
    private val running = Mutex()

    /** Whether either setting wants checks run at all. */
    private val enabled: Boolean
        get() = AppSettings.syncDownloadedPlaylists.value || AppSettings.downloadLikedSongs.value

    /**
     * Follows the two settings and the Wi-Fi rule their schedule depends on.
     *
     * Off, this never touches WorkManager, which is initialised on demand for
     * that reason: switches that default to off should cost a launch nothing.
     */
    fun init(app: Application) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch {
            var was: Pair<Boolean, Boolean>? = null
            AppSettings.syncDownloadedPlaylists
                .combine(AppSettings.downloadLikedSongs) { playlists, liked -> playlists to liked }
                .combine(AppSettings.wifiOnlyDownloads) { settings, wifiOnly -> settings to wifiOnly }
                .distinctUntilChanged()
                .collect { (settings, wifiOnly) ->
                    val (playlists, liked) = settings
                    val before = was
                    if (playlists || liked) {
                        schedule(app, wifiOnly, replace = before != null)
                        // Only a switch just turned on, not every launch with
                        // one already on: the catch-up below handles those.
                        val turnedOn = before != null &&
                            ((playlists && !before.first) || (liked && !before.second))
                        if (turnedOn) checkNow(app)
                    } else if (before != null) {
                        cancel(app)
                    }
                    was = settings
                }
        }
        scope.launch {
            // Anything that turns a song starred, from any surface: the player,
            // a menu, the notification. The library cache splices the star in
            // as soon as the server accepts it, and this reads that store, so a
            // like made on another device counts too — it arrives with the
            // sync's next store instead. The cache is loaded before its ids
            // are read, or the disk load would read as a run of new stars.
            SubsonicLibraryCache.ensureLoaded()
            var before = SubsonicLibraryCache.cachedStarred().mapTo(HashSet()) { it.id }
            SubsonicLibraryCache.starredChanged.collect {
                val now = SubsonicLibraryCache.cachedStarred()
                val newlyStarred = now.any { it.id !in before }
                before = now.mapTo(HashSet()) { it.id }
                if (newlyStarred && AppSettings.downloadLikedSongs.value) checkLikedSoon(app)
            }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                if (enabled && catchUpDue(app)) checkNow(app)
            }
        })
    }

    /**
     * Queues a check to run as soon as its conditions allow.
     *
     * @param approved also fetches the batches over [ASK_ABOVE], and replaces a
     *   check still waiting so that the answer is not lost to one that won't.
     */
    fun checkNow(context: Context, approved: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<PlaylistSyncWorker>()
            .setConstraints(constraints(AppSettings.wifiOnlyDownloads.value))
            .setInputData(workDataOf(KEY_APPROVED to approved))
            .build()
        // Replace, never keep: a waiting check is the same errand this one is,
        // and a finished one leaves its name behind — keep would read that name
        // as work still owed and silently do nothing, forever.
        WorkManager.getInstance(context)
            .enqueueUniqueWork(ONE_OFF_WORK, ExistingWorkPolicy.REPLACE, request)
    }

    /**
     * Queues a look at the starred list, where a new star lands,
     * [LIKED_SETTLE_SECONDS] from now. Replaces one still waiting, so the
     * wait restarts with every star.
     */
    private fun checkLikedSoon(context: Context) {
        val request = OneTimeWorkRequestBuilder<PlaylistSyncWorker>()
            .setConstraints(constraints(AppSettings.wifiOnlyDownloads.value))
            .setInitialDelay(LIKED_SETTLE_SECONDS, TimeUnit.SECONDS)
            .setInputData(workDataOf(KEY_LIKED_ONLY to true))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(LIKED_WORK, ExistingWorkPolicy.REPLACE, request)
    }

    internal fun cancel(context: Context) {
        val work = WorkManager.getInstance(context)
        work.cancelUniqueWork(PERIODIC_WORK)
        work.cancelUniqueWork(ONE_OFF_WORK)
        work.cancelUniqueWork(LIKED_WORK)
    }

    private fun schedule(context: Context, wifiOnly: Boolean, replace: Boolean) {
        val request = PeriodicWorkRequestBuilder<PlaylistSyncWorker>(
            PERIOD_HOURS,
            TimeUnit.HOURS,
            FLEX_HOURS,
            TimeUnit.HOURS,
        ).setConstraints(constraints(wifiOnly)).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            if (replace) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    private fun constraints(wifiOnly: Boolean): Constraints = Constraints.Builder()
        .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresBatteryNotLow(true)
        .setRequiresStorageNotLow(true)
        .build()

    private fun catchUpDue(context: Context): Boolean =
        System.currentTimeMillis() - prefs(context).getLong(KEY_LAST_CHECK, 0L) >= CATCH_UP_MILLIS

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- A check ------------------------------------------------------------

    /**
     * Goes through every eligible playlist in turn, then the starred songs.
     *
     * Only a check that read every list to its end is stamped as done, so
     * one that failed partway is due again the next time the app is opened.
     *
     * @param likedOnly the quick look after a star: the starred list as the
     *   cache already holds it, and nothing else. Never stamped, since it
     *   reads no whole page off the network.
     */
    internal suspend fun check(
        context: Context,
        approved: Boolean,
        likedOnly: Boolean = false,
        progress: SyncProgress? = null,
    ) {
        // An approval or a star waits its turn: the check already running may
        // be past the part that would have covered it. Anything else would
        // only repeat that check.
        if (approved || likedOnly) running.lock() else if (!running.tryLock()) return
        try {
            if (!storageWritable(context)) return
            var whole = true
            if (AppSettings.syncDownloadedPlaylists.value) {
                for (id in Downloads.collections.value.keys) {
                    if (!AppSettings.syncDownloadedPlaylists.value || !AppSettings.downloadsAllowedNow) {
                        whole = false
                        break
                    }
                    val record = Downloads.collections.value[id] ?: continue
                    val browseId = syncableBrowseId(record) ?: continue
                    val listing = readWholePlaylist(
                        first = { YtMusicRepository.browseSongs(browseId) },
                        more = { YtMusicRepository.moreSongs(it) },
                    )
                    if (!listing.complete) whole = false
                    update(context, record, listing, approved, progress = progress)
                    delay(PAUSE_MILLIS)
                }
            }
            if (AppSettings.downloadLikedSongs.value) {
                if (!AppSettings.downloadsAllowedNow ||
                    !checkLiked(context, approved, likedOnly, progress)
                ) whole = false
            }
            if (whole && !likedOnly) prefs(context).edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
        } finally {
            running.unlock()
        }
    }

    /**
     * Brings the downloaded starred songs up to date with the server's list.
     *
     * With no record of them yet this is the first fill, which reads the whole
     * list and fetches it without asking: turning the setting on was the ask.
     * After that a [newestOnly] look reads the list as the library cache
     * already holds it — a star made on this device is spliced in before this
     * runs, and one made elsewhere arrives with the sync's next store — and
     * leaves nothing deeper to ask, since the cache holds the whole list.
     *
     * Only ever adds, like the playlists: un-starring a song keeps its file.
     *
     * @return whether the list was read in full.
     */
    private suspend fun checkLiked(
        context: Context,
        approved: Boolean,
        newestOnly: Boolean,
        progress: SyncProgress? = null,
    ): Boolean {
        // The cache always holds the whole starred list, so it answers "read
        // to the end" either way; the server is asked first so a star made on
        // another device is not held for the next sync. The cache answers only
        // after a failed ask — an empty answer is the server's own truth — and
        // it must be loaded off disk before it is read, since the field starts
        // empty every process and an unloaded cache would pass for a list with
        // nothing in it.
        SubsonicLibraryCache.ensureLoaded()
        val subsonic = SubsonicRepository.client() ?: return false
        val rows = runCatching { SubsonicRepository.refreshStarred(subsonic) }.getOrNull()
        val usingCache = rows == null
        val effective = rows ?: SubsonicLibraryCache.cachedStarred()
        Log.d(TAG, "liked check: rows=${effective.size} fromCache=$usingCache newestOnly=$newestOnly approved=$approved")
        // Neither the server nor the cache said anything: nothing was read, and
        // stamping a whole check over it would hold the first fill until the
        // next scheduled one.
        if (effective.isEmpty() && usingCache) return false
        val key = SubsonicRepository.activeSource()?.config?.id.orEmpty()
        val songs = effective.map { row -> SubsonicSongs.songOf(row, key, subsonic) }
        val existing = Downloads.collections.value[Downloads.LIKED_COLLECTION_ID]
        val listing = Listing(songs, complete = true, cover = effective.firstOrNull()?.coverArt?.let {
            subsonic.coverArtUrl(it)
        })
        val record = existing ?: SavedCollection(
            id = Downloads.LIKED_COLLECTION_ID,
            title = context.getString(R.string.liked_songs),
            thumbnailUrl = listing.cover,
            playlist = true,
        )
        update(
            context,
            record,
            listing,
            approved = approved,
            create = existing == null,
            // The download following each star is answer enough; a
            // notification for every heart would be noise.
            announce = !newestOnly,
            progress = progress,
        )
        return listing.complete
    }

    /**
     * @param create write the record even though it is not on file, for the
     *   first fill of the liked songs. Otherwise a record that has gone
     *   missing was deleted meanwhile and is left gone.
     * @param announce post a notification saying how many arrived.
     */
    private suspend fun update(
        context: Context,
        record: SavedCollection,
        listing: Listing,
        approved: Boolean,
        create: Boolean = false,
        announce: Boolean = true,
        progress: SyncProgress? = null,
    ) {
        val fresh = newTracks(listing.songs, record)
        val notification = record.id.hashCode()
        if (fresh.isEmpty()) {
            notifications(context)?.cancel(notification)
            return
        }
        if (fresh.size > ASK_ABOVE && !approved) {
            post(context, notification, askNotification(context, notification, record.title, fresh.size))
            return
        }
        // Already on the device for some other reason: joins the playlist
        // without being fetched again.
        val saved = Downloads.saved.value
        val (onDevice, missing) = fresh.partition { it.videoId in saved }
        val cover = listing.cover ?: record.thumbnailUrl?.takeIf { it.startsWith("http") }
        val fetch = missing.map { song ->
            if (song.thumbnailUrl.isNullOrBlank() && cover != null) song.copy(thumbnailUrl = cover) else song
        }
        // A batch worth watching announces itself while it runs; a couple of
        // tracks land quietly under the done notification that follows.
        if (progress != null && fetch.size >= SyncProgress.QUIET_BELOW) {
            progress.batch(fetch.map { it.videoId })
            progress.begin(record.title)
        }
        val handled = onDevice.mapTo(HashSet()) { it.videoId }
        // Large fills land in slices, the record growing with each one: a
        // collection of thousands is on the Downloads page from its first fifty
        // rather than after its last, and a run stopped halfway keeps whatever
        // landed — the rest stays un-named, so the next check tries it again.
        // Nothing to fetch is one empty slice, so the record still gets written:
        // a first fill of tracks already saved for other reasons is filed whole.
        val slices = if (fetch.isEmpty()) listOf(emptyList()) else fetch.chunked(DOWNLOAD_CHUNK)

        // Names what landed, in the listing's own order — called per slice, and
        // also when the run is cancelled halfway: the collection a listener
        // started by approving a big fill exists from its first slice, whatever
        // stopped the rest.
        fun writeRecord(): Boolean {
            val current = Downloads.collections.value[record.id] ?: record.takeIf { create } ?: return false
            val order = listingToRecord(listing.songs, current, handled)
            Downloads.rememberCollection(
                DownloadTarget(
                    id = current.id,
                    title = current.title,
                    subtitle = current.subtitle,
                    thumbnailUrl = current.thumbnailUrl,
                    playlist = true,
                ),
                order,
            )
            return true
        }

        try {
            for ((index, slice) in slices.withIndex()) {
                val last = index == slices.lastIndex
                handled += Downloads.downloadNow(context, slice, record.title)
                Log.d(TAG, "liked update: id=${record.id} slice=${index + 1}/${slices.size} handled=${handled.size} create=$create approved=$approved")

                // Read again per slice: the listener may have deleted this
                // download meanwhile, and writing the record back would bring it
                // back from the dead. A record that has gone missing was deleted
                // meanwhile and is left gone.
                if (!writeRecord()) return
                val arrived = missing.count { it.videoId in handled && it.videoId in Downloads.saved.value }
                if (announce && last && arrived > 0) {
                    post(context, notification, doneNotification(context, record.title, arrived))
                }
            }
        } catch (e: CancellationException) {
            // A cancelled run keeps what landed: name it before surfacing the
            // cancellation, so the collection on the Downloads page agrees with
            // the files on the device.
            if (handled.isNotEmpty()) writeRecord()
            throw e
        }
    }

    /**
     * Below Android 10 an exported download needs a permission only a window can
     * ask for, and every track would fail for the want of it.
     */
    private fun storageWritable(context: Context): Boolean =
        !AppSettings.exportDownloads.value || !DownloadStore.needsLegacyPermission() ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    // ---- Reading a playlist -------------------------------------------------

    /**
     * @property complete whether this reached the end of the playlist. False
     *   when a request failed; [songs] is then whatever came before it, which is
     *   still worth acting on since a check only ever adds.
     */
    internal class Listing(val songs: List<Song>, val complete: Boolean, val cover: String? = null)

    /**
     * Every track in a playlist, however many pages it runs to.
     *
     * Its own walk rather than [YtMusicRepository.allSongs], which stops at a
     * page limit and turns a failed page into a shorter list without saying so.
     * Every page is read every time: a new track can be anywhere in a playlist,
     * and one added and one removed leave its count unchanged.
     *
     * Only the rows a page lists as its own, so the suggestions YouTube offers
     * to round a playlist out are never taken for part of it.
     */
    internal suspend fun readWholePlaylist(
        first: suspend () -> Result<YtMusicRepository.SongPage>,
        more: suspend (String) -> Result<YtMusicRepository.SongPage>,
    ): Listing {
        val opening = first().getOrNull() ?: return Listing(emptyList(), complete = false)
        val cover = opening.header?.thumbnailUrl
        val songs = LinkedHashMap<String, Song>()
        opening.songs.forEach { songs.putIfAbsent(it.videoId, it) }
        var next = opening.continuation
        while (next != null) {
            delay(PAUSE_MILLIS)
            val page = more(next).getOrNull() ?: return Listing(songs.values.toList(), complete = false, cover)
            val before = songs.size
            page.songs.forEach { songs.putIfAbsent(it.videoId, it) }
            // A page with nothing new is a feed that has looped back on itself
            // with a token still attached, not one with more to give.
            if (songs.size == before) break
            next = page.continuation
        }
        return Listing(songs.values.toList(), complete = true, cover)
    }

    /**
     * What a check looks at, under the id YouTube answers to: a playlist is
     * filed under whichever id it was downloaded from, with or without its `VL`.
     *
     * Null for an album, for the downloaded liked songs — their own pass reads
     * the server's starred list, no YouTube page — and for the two kinds of
     * playlist with no YouTube copy to compare against: Spotify's own and
     * those imported to this device.
     */
    internal fun syncableBrowseId(record: SavedCollection): String? {
        val id = record.id
        return when {
            !record.playlist || ':' in id || id.startsWith("MP") -> null
            id == Downloads.LIKED_COLLECTION_ID -> null
            id.startsWith("VL") -> id
            else -> "VL$id"
        }
    }

    /** The tracks in [listing] that [record] has never named. */
    internal fun newTracks(listing: List<Song>, record: SavedCollection): List<Song> {
        val known = record.videoIds.toHashSet()
        return listing.filter { it.videoId !in known }
    }

    /**
     * [listing] without whatever is still to be dealt with, in the playlist's
     * own order. A track left out stays new, so the next check tries it again.
     */
    internal fun listingToRecord(listing: List<Song>, record: SavedCollection, handled: Set<String>): List<Song> {
        val known = record.videoIds.toHashSet()
        return listing.filter { it.videoId in known || it.videoId in handled }
    }

    // ---- Notifications ------------------------------------------------------

    private fun notifications(context: Context): NotificationManager? =
        context.getSystemService(NotificationManager::class.java)

    private fun post(context: Context, id: Int, notification: Notification) {
        val manager = notifications(context) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.playlist_updates_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) },
        )
        runCatching { manager.notify(id, notification) }
            .onFailure { Log.w(TAG, "playlist update not posted: ${it.message}") }
    }

    private fun askNotification(context: Context, id: Int, playlist: String, count: Int): Notification {
        val approve = PendingIntent.getBroadcast(
            context,
            id,
            Intent(context, PlaylistSyncApproval::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return builder(context)
            .setContentTitle(context.getString(R.string.playlist_sync_ask_title, playlist, count))
            .setContentText(context.getString(R.string.playlist_sync_ask_text))
            .setContentIntent(approve)
            .build()
    }

    private fun doneNotification(context: Context, playlist: String, count: Int): Notification {
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return builder(context)
            .setContentTitle(context.getString(R.string.playlist_sync_done_title, playlist, count))
            .setContentIntent(open)
            .build()
    }

    private fun builder(context: Context) = NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification_logo)
        .setAutoCancel(true)
}

/** The scheduled half of [PlaylistSync]; every trigger ends up here. */
class PlaylistSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // Turned off in a run of the app that died before it could cancel this.
        if (!AppSettings.syncDownloadedPlaylists.value && !AppSettings.downloadLikedSongs.value) {
            PlaylistSync.cancel(applicationContext)
            return Result.success()
        }
        val progress = SyncProgress(this)
        try {
            PlaylistSync.check(
                applicationContext,
                approved = inputData.getBoolean(PlaylistSync.KEY_APPROVED, false),
                likedOnly = inputData.getBoolean(PlaylistSync.KEY_LIKED_ONLY, false),
                progress = progress,
            )
        } finally {
            progress.stop()
        }
        // Never a retry: an incomplete check is due again when the app next
        // opens, and a playlist that has been deleted online would otherwise
        // have WorkManager retrying it for as long as the setting stays on.
        return Result.success()
    }
}

/** The tap on a "new songs in this playlist" notification. */
class PlaylistSyncApproval : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        PlaylistSync.checkNow(context, approved = true)
    }
}

/**
 * The standing notification while a sync check's batch of downloads runs.
 *
 * A first fill can spend five quiet minutes in the background, and a download
 * is the one thing this app does that a user starts and then leaves — the
 * WorkerManager job keeps the work alive, but nothing says it is alive. This
 * promotes the worker itself to a foreground service (the one exemption the
 * background-start rules grant a job) and republishes the notification twice a
 * second off [DownloadSession], where every track of the batch already
 * reports — the same manager list the tapped downloads read, so the two never
 * disagree.
 *
 * Promotion happens only when a batch worth watching starts: a quick look that
 * fetches one star posts nothing. When the batch ends — or the worker is
 * cancelled from the notification — [stop] takes it down and the check's own
 * done notification, if one is owed, follows.
 */
class SyncProgress(private val worker: CoroutineWorker) {

    private val app: Context = worker.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var poller: Job? = null

    /** The batch now downloading, by the ids [DownloadSession.queued] filed. */
    @Volatile
    private var ids: Set<String> = emptySet()

    /** What the batch is filling — the collection or playlist's own name. */
    @Volatile
    private var title: String = ""

    /**
     * Promotes the worker and starts republishing. A promotion the system
     * refuses (no notification permission, a rule this app's exemption does not
     * cover) leaves the batch running as it was; the notification was a
     * courtesy, not a condition.
     */
    suspend fun begin(title: String) {
        this.title = title
        createChannel()
        val info = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            androidx.work.ForegroundInfo(
                NOTIFICATION_ID,
                build(),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            androidx.work.ForegroundInfo(NOTIFICATION_ID, build())
        }
        runCatching { worker.setForeground(info) }
            .onFailure { Log.w(PlaylistSync.TAG, "sync progress not promoted: ${it.message}") }
        poller?.cancel()
        poller = scope.launch {
            while (isActive) {
                post()
                delay(REFRESH_MS)
            }
        }
    }

    /** Names the tracks of the batch about to run, so only those are counted. */
    fun batch(ids: List<String>) {
        this.ids = ids.toSet()
    }

    /** Takes the notification down; safe however many times it is called. */
    fun stop() {
        poller?.cancel()
        poller = null
        runCatching { notifications()?.cancel(NOTIFICATION_ID) }
    }

    private fun post() {
        runCatching { notifications()?.notify(NOTIFICATION_ID, build()) }
            .onFailure { Log.w(PlaylistSync.TAG, "sync progress not posted: ${it.message}") }
    }

    private fun build(): Notification {
        val session = DownloadSession.state.value
        val items = when {
            ids.isEmpty() -> session.items
            else -> session.items.filter { it.videoId in ids }
        }
        val total = maxOf(items.size, ids.size)
        val done = items.count { it.progress is DownloadProgress.Done }
        val failed = items.count { it.progress is DownloadProgress.Failed }
        val running = items.filter { it.progress is DownloadProgress.Running }
        val current = running.firstOrNull()?.song

        // The batch's own bar, not one worker's: a settled track is whole
        // whichever way it settled, so a failure fills the bar rather than
        // pinning it a step short of the end forever.
        val fraction = when {
            total == 0 -> 0
            else -> {
                val progress = items.sumOf { item ->
                    when (val p = item.progress) {
                        is DownloadProgress.Running -> p.fraction.toDouble()
                        DownloadProgress.Queued -> 0.0
                        else -> 1.0
                    }
                }
                (progress / total * 100).toInt().coerceIn(0, 100)
            }
        }

        val text = when {
            total == 0 -> "Starting"
            Downloads.paused.value -> when {
                failed > 0 -> "Paused · $done of $total · $failed failed"
                else -> "Paused · $done of $total"
            }
            current == null -> when {
                failed > 0 -> "$done of $total · $failed failed"
                else -> "$done of $total"
            }
            running.size > 1 -> "$done of $total · ${running.size} at once"
            else -> "$done of $total · ${current.artist} — ${current.title}"
        }

        val cancel = PendingIntent.getBroadcast(
            app,
            0,
            Intent(app, PlaylistSyncCancel::class.java)
                .setAction(PlaylistSyncCancel.CANCEL_WORK)
                .putExtra(PlaylistSyncCancel.EXTRA_WORK_ID, worker.id.toString()),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val hold = PendingIntent.getBroadcast(
            app,
            1,
            Intent(app, DownloadPauseReceiver::class.java)
                .setAction(DownloadPauseReceiver.TOGGLE_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(app, PlaylistSync.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, fraction, total == 0 || running.isEmpty())
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, if (Downloads.paused.value) "Resume" else "Pause", hold)
            .addAction(0, "Cancel", cancel)
            .build()
    }

    private fun notifications(context: Context = app): NotificationManager? =
        context.getSystemService(NotificationManager::class.java)

    private fun createChannel() {
        notifications()?.createNotificationChannel(
            NotificationChannel(
                PlaylistSync.CHANNEL_ID,
                app.getString(R.string.playlist_updates_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) },
        )
    }

    companion object {
        private const val REFRESH_MS = 500L

        /** Distinct from the download service's, which Media3 neither owns. */
        private const val NOTIFICATION_ID = 0x8176

        /**
         * The most a quick look may fetch and still go unannounced: one star
         * arriving is the answer to the star, not news, and a notification per
         * heart would be churn.
         */
        internal const val QUIET_BELOW = 3
    }
}

/** The tap on the standing notification's Cancel: the whole check stops there. */
class PlaylistSyncCancel : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != CANCEL_WORK) return
        val id = intent.getStringExtra(EXTRA_WORK_ID)
            ?.let { runCatching { java.util.UUID.fromString(it) }.getOrNull() }
            ?: return
        WorkManager.getInstance(context).cancelWorkById(id)
    }

    companion object {
        const val CANCEL_WORK = "com.spacemusic.download.CANCEL_SYNC"
        const val EXTRA_WORK_ID = "work_id"
    }
}

/**
 * The tap on a download surface's Pause (or Resume): the queue's hold, shared by
 * the sync notification, the download service's and the manager page — one
 * state, so pausing in one of them reads in all the others.
 */
class DownloadPauseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TOGGLE_PAUSE) return
        Downloads.setPaused(!Downloads.paused.value)
    }

    companion object {
        const val TOGGLE_PAUSE = "com.spacemusic.download.TOGGLE_PAUSE"
    }
}
