package com.spacemusic.data.albums

import android.app.Application
import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.spacemusic.data.TrackLog
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.settings.SyncPeriodicity
import com.spacemusic.data.smartplaylist.SmartPlaylists
import com.spacemusic.data.sources.SourceRegistry
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.data.subsonic.SubsonicSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit

/**
 * Keeps an eye on the server while the app is closed.
 *
 * [SubsonicSync] only runs while there is a process to run it in. This is
 * what makes one: Android starts the app in the background now and then, with
 * nothing on the screen, and in that moment the library syncs if it is due,
 * the albums that arrived are announced, and so is the anniversary of the day.
 *
 * With nothing new, a look is one small question to the server — its newest
 * albums — and with no server in reach it is over at once.
 */
object LibraryWatch {

    private const val TAG = "SpaceMusic"
    private const val WORK = "library-watch"

    /** Every hour while there are albums to announce: Android gathers these with whatever else wakes the phone. */
    private const val NEWS_HOURS = 1L
    private const val ANNIVERSARY_HOURS = 3L

    /** A job is stopped after ten minutes. A sync cut short takes over where it stopped. */
    private const val LONGEST_MS = 9 * 60_000L
    private const val NEWEST = 50

    /** Days looked up in one go, off a mobile plan and on it. */
    private const val DATES_AT_ONCE = 60

    /** Before this hour nobody wants to hear about an anniversary. */
    private const val ANNIVERSARY_FROM_HOUR = 9

    /** This many albums back under names the library already had are a server that read its files anew. */
    private const val RENUMBERED = 5

    /** The albums the listener has been told of, or had before there was anyone to tell. */
    @Serializable
    internal data class Known(
        val server: String = "",
        val ids: Set<String> = emptySet(),
        val names: Set<String> = emptySet(),
        /** The last day whose anniversaries were announced, as days since 1970. */
        val anniversariesOn: Long = 0L,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val looking = Mutex()

    /** How often to look, in hours. Null when there is nothing to look for. */
    internal fun hours(sync: SyncPeriodicity, newAlbums: Boolean, anniversaries: Boolean, library: Boolean): Long? =
        listOfNotNull(
            sync.hours?.toLong(),
            NEWS_HOURS.takeIf { newAlbums },
            ANNIVERSARY_HOURS.takeIf { anniversaries },
        ).minOrNull()?.takeIf { library }

    private fun hours(): Long? = hours(
        AppSettings.subsonicSyncPeriodicity.value,
        AppSettings.notifyNewAlbums.value,
        AppSettings.notifyAnniversaries.value,
        SourceRegistry.libraryConfigured.value,
    )

    /** Follows the settings for as long as the app is up; the schedule itself outlives it. */
    fun init(app: Application) {
        AlbumDates.init(app)
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            combine(
                AppSettings.subsonicSyncPeriodicity,
                AppSettings.notifyNewAlbums,
                AppSettings.notifyAnniversaries,
                SourceRegistry.libraryConfigured,
                ::hours,
            ).distinctUntilChanged().collect { every ->
                val work = WorkManager.getInstance(app)
                if (every == null) {
                    work.cancelUniqueWork(WORK)
                } else {
                    // UPDATE keeps the turn it is on: opening the app every
                    // half hour must not put the next look off for ever.
                    work.enqueueUniquePeriodicWork(
                        WORK,
                        ExistingPeriodicWorkPolicy.UPDATE,
                        PeriodicWorkRequestBuilder<LibraryWatchWorker>(every, TimeUnit.HOURS).build(),
                    )
                }
            }
        }
    }

    /** One look. Never throws but to be cancelled: what it could not do is there for the next. */
    internal suspend fun look(context: Context) = looking.withLock {
        withTimeoutOrNull(LONGEST_MS) {
            SubsonicLibraryCache.ensureLoaded()
            step("new albums") { newAlbums(context) }
            step("anniversaries") { anniversaries(context, LocalDateTime.now()) }
        }
        Unit
    }

    private suspend fun step(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            TrackLog.d(TAG, "$what not looked at: ${failure.message}")
        }
    }

    private suspend fun newAlbums(context: Context) {
        val source = SubsonicRepository.activeSource() ?: return
        val subsonic = source.client() ?: return
        val newest = subsonic.albums("newest", NEWEST)
        val store = File(context.filesDir, "library-watch.json")
        val before = read(store)
        val server = "${source.config.id}|${subsonic.canonicalBase}"
        val arrived = fresh(before, server, newest)
        // The library first, so that the page a notification opens is on the
        // phone by the time it is tapped.
        if (arrived.isNotEmpty() && AppSettings.subsonicSyncPeriodicity.value != SyncPeriodicity.OFF) {
            SubsonicSync.start(context)
        } else {
            SubsonicSync.startIfDue(context)
        }
        SubsonicSync.await()
        // The whole list when it was read, since more may have come than the newest hold.
        val library = SubsonicLibraryCache.cachedAlbums()
        val news = fresh(before, server, (newest + library).distinctBy { it.id })
        write(store, seen(before, server, newest + library))
        if (AppSettings.notifyNewAlbums.value) AlbumNotices.announceNew(context, news, subsonic)
    }

    private suspend fun anniversaries(context: Context, now: LocalDateTime) {
        if (!AppSettings.notifyAnniversaries.value) return
        val albums = SubsonicLibraryCache.cachedAlbums()
        if (albums.isEmpty()) return
        val store = File(context.filesDir, "library-watch.json")
        val today = now.toLocalDate()
        if (now.hour >= ANNIVERSARY_FROM_HOUR && read(store).anniversariesOn != today.toEpochDay()) {
            val turned = turnedOn(today)
            write(store, read(store).copy(anniversariesOn = today.toEpochDay()))
            if (turned.isNotEmpty()) AlbumNotices.announceAnniversaries(context, turned, SubsonicRepository.client())
        }
        // Tomorrow's, while the phone is awake anyway and on nobody's data plan.
        if (AppSettings.meteredConnection.value == false && SubsonicRepository.serverOnline.value) {
            val tags = SmartPlaylists.nativeClient()
            AlbumDates.fill(albums, DATES_AT_ONCE) { id -> tags?.album(id) }
        }
    }

    /** The library's albums that turn a year older on [day]. */
    internal suspend fun turnedOn(day: LocalDate): List<Anniversaries.Turned> {
        SubsonicLibraryCache.ensureSongsLoaded()
        return Anniversaries.on(
            day,
            SubsonicLibraryCache.cachedAlbums(),
            dayOf = AlbumDates::dayOf,
            plays = { album -> SubsonicLibraryCache.songsOfAlbum(album.id).sumOf { it.playCount ?: 0L } },
            starred = { SubsonicLibraryCache.isAlbumStarred(it.id) },
        )
    }

    /** The albums of [rows] that were not there before, the latest first. None at all on a first look. */
    internal fun fresh(known: Known, server: String, rows: List<SubsonicAlbum>): List<SubsonicAlbum> {
        if (known.server != server || known.ids.isEmpty()) return emptyList()
        val unseen = rows.filter { it.id !in known.ids }.sortedByDescending { it.created.orEmpty() }
        val (again, news) = unseen.partition { AlbumNames.exactKey(it) in known.names }
        return if (again.size >= RENUMBERED) news else unseen
    }

    /** [known] with [rows] in it. Another server is another library. */
    internal fun seen(known: Known, server: String, rows: List<SubsonicAlbum>): Known {
        val same = known.takeIf { it.server == server } ?: Known(anniversariesOn = known.anniversariesOn)
        return same.copy(
            server = server,
            ids = same.ids + rows.map { it.id },
            names = same.names + rows.map(AlbumNames::exactKey),
        )
    }

    private fun read(file: File): Known =
        runCatching { json.decodeFromString(Known.serializer(), file.readText()) }.getOrDefault(Known())

    private fun write(file: File, known: Known) {
        val pending = File(file.parentFile, "${file.name}.tmp")
        pending.writeText(json.encodeToString(Known.serializer(), known))
        pending.renameTo(file)
    }
}

/** Android's way in to [LibraryWatch]. */
class LibraryWatchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        LibraryWatch.look(applicationContext)
        // Never a retry: the next look makes up for this one.
        return Result.success()
    }
}
