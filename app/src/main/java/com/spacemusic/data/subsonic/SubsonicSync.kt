package com.spacemusic.data.subsonic

import android.content.Context
import com.spacemusic.data.TrackLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Fills [SubsonicLibraryCache] from the server, in the background.
 *
 * The whole library — artists, albums, every track's metadata, the starred
 * songs, the playlists, the genres — is read once into the device's storage
 * and refreshed on the listener's schedule, so the app opens on its own
 * library and browsing never waits on the network. The walk is sequential
 * enough to be gentle (three album reads at a time) and incremental (an
 * album whose track count is unchanged is not re-read), and it never blocks
 * the screens: they serve the cache, and when this finishes they gain
 * whatever changed.
 *
 * Runs are deduplicated — [start] while one is running joins nothing and
 * starts nothing — and every run ends with a timestamp the settings sheet
 * and the auto-scheduler read.
 */
object SubsonicSync {

    private const val TAG = "SpaceMusic"
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    sealed interface State {
        data object Idle : State
        /** [phase] names the step; [done] of [total] items are through it. */
        data class Running(val phase: String, val done: Int, val total: Int) : State
        data class Succeeded(val at: Long, val tracks: Int, val albums: Int) : State
        data class Failed(val message: String, val at: Long) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var running: Job? = null

    /** Starts a sync unless one is running. Never blocks; answers immediately. */
    fun start(context: Context) {
        if (running?.isActive == true) return
        running = scope.launch { runCatching { sync(context) } }
    }

    /**
     * Syncs when the periodicity says it is due — at app start and once an
     * hour while the process is alive. [periodicityHours] null means off.
     */
    fun startAuto(context: Context, periodicityHours: () -> Int?) {
        scope.launch {
            val hours = periodicityHours()
            if (hours != null && due(hours)) start(context)
            while (true) {
                delay(60 * 60 * 1000L)
                val next = periodicityHours()
                if (next != null && due(next)) start(context)
            }
        }
    }

    private fun due(periodicityHours: Int): Boolean =
        System.currentTimeMillis() - SubsonicLibraryCache.lastSyncAt >= periodicityHours * 3_600_000L

    /**
     * The whole walk. Throws only what the caller asked to hear about; every
     * partial answer is already written, so a failed run resumes where it
     * stopped next time.
     */
    suspend fun sync(context: Context): State = withContext(Dispatchers.IO) {
        SubsonicLibraryCache.init(context)
        SubsonicLibraryCache.ensureLoaded()
        val subsonic = SubsonicRepository.client()
        val serverKey = SubsonicRepository.activeSource()?.config?.id.orEmpty()
        if (subsonic == null) {
            State.Failed("No Subsonic server configured", System.currentTimeMillis()).also { _state.value = it }
        } else {
            _state.value = State.Running("Library", 0, 0)
            try {
                val startedAt = System.currentTimeMillis()

                val (artists, genres) = coroutineScope {
                    val a = async { runCatching { subsonic.artists() }.getOrElse { it -> throw it }.flatMap { it.artist } }
                    val g = async { runCatching { subsonic.genres() }.getOrDefault(emptyList()) }
                    a.await() to g.await().map { it.value }
                }
                SubsonicLibraryCache.storeArtists(artists)
                SubsonicLibraryCache.storeGenres(genres)

                _state.value = State.Running("Albums", 0, 0)
                val previousCounts = SubsonicLibraryCache.cachedAlbums()
                    .associate { it.id to it.songCount }
                val albums = buildList {
                    var offset = 0
                    while (true) {
                        val page = runCatching { subsonic.albums(type = "alphabeticalByName", size = 500, offset = offset) }
                            .getOrElse { error -> throw error }
                        if (page.isEmpty()) break
                        addAll(page)
                        offset += page.size
                        _state.value = State.Running("Albums", offset, offset + 500)
                        if (page.size < 500) break
                    }
                }
                SubsonicLibraryCache.storeAlbums(albums)

                // One read per album, three at a time, skipping albums whose
                // stored track count matches — the only cheap signal the list
                // gives that its songs are unchanged.
                var done = 0
                val semaphore = Semaphore(3)
                coroutineScope {
                    albums.map { album ->
                        async {
                            semaphore.withPermit {
                                // Unchanged is judged against what the last
                                // sync stored — not against the fresh list,
                                // which of course agrees with itself — and
                                // only when the album's tracks are actually
                                // held: metadata without them is not a sync.
                                val storedCount = previousCounts[album.id]
                                val holdsTracks = SubsonicLibraryCache.songsOfAlbum(album.id).isNotEmpty()
                                if (!holdsTracks || storedCount != album.songCount) {
                                    runCatching {
                                        subsonic.album(album.id)?.song?.let { rows ->
                                            SubsonicLibraryCache.storeSongs(album.id, rows)
                                        }
                                    }.onFailure { TrackLog.d(TAG, "album ${album.name} skipped: ${it.message}") }
                                }
                                done++
                                _state.value = State.Running("Tracks", done, albums.size)
                            }
                        }
                    }.awaitAll()
                }

                // The songs just stored consolidate into one file, so the next
                // launch parses the library once rather than per album.
                SubsonicLibraryCache.writeSongsSnapshot()

                // The popularity rankings an artist page opens on: refreshed
                // for a bounded batch each sync — the artists with no ranking
                // yet first, then the stalest — so the library fills ahead of
                // the listener reaching any given page instead of every page
                // opening on a fetch.
                SubsonicLibraryCache.ensureLoaded()
                val ranked = SubsonicLibraryCache.cachedAlbums()
                    .filter { it.artistId != null && it.artist.isNotBlank() }
                    .associate { it.artistId.orEmpty() to it.artist }
                val now = System.currentTimeMillis()
                val candidates = ranked.entries
                    .map { (id, name) ->
                        val age = SubsonicLibraryCache.ytArtistOf(id)?.fetchedAt ?: 0L
                        Triple(id, name, age)
                    }
                    .sortedBy { it.third }
                    .take(RANKINGS_PER_SYNC)
                if (candidates.isNotEmpty()) {
                    _state.value = State.Running("Rankings", 0, candidates.size)
                    var done = 0
                    for ((id, name, _) in candidates) {
                        runCatching {
                            SubsonicRepository.artistMetadata(
                                SubsonicArtist(id = id, name = name),
                                subsonic,
                                serverKey,
                            )
                        }
                        done++
                        _state.value = State.Running("Rankings", done, candidates.size)
                        kotlinx.coroutines.delay(RANKING_PACE_MS)
                    }
                }

                runCatching { subsonic.starred() }.getOrNull()?.let { SubsonicLibraryCache.storeStarred(it) }
                // The starred artists ride along — the Library page's Favorite
                // artists shelf, which the offline page would otherwise drop.
                runCatching { subsonic.starredArtists() }.getOrNull()
                    ?.let { SubsonicLibraryCache.storeStarredArtists(it) }
                runCatching { subsonic.starredAlbums() }.getOrNull()
                    ?.let { SubsonicLibraryCache.storeStarredAlbums(it) }
                val lists = runCatching { subsonic.playlists() }.getOrNull().orEmpty()
                SubsonicLibraryCache.storePlaylists(lists)
                _state.value = State.Running("Playlists", 0, lists.size)
                var listed = 0
                coroutineScope {
                    lists.map { list ->
                        async {
                            semaphore.withPermit {
                                runCatching { subsonic.playlist(list.id)?.entry?.let { SubsonicLibraryCache.storePlaylistSongs(list.id, it) } }
                                listed++
                                _state.value = State.Running("Playlists", listed, lists.size)
                            }
                        }
                    }.awaitAll()
                }

                SubsonicLibraryCache.markSynced(startedAt)
                State.Succeeded(
                    startedAt,
                    SubsonicLibraryCache.cachedSongs().size,
                    albums.size,
                ).also { _state.value = it }
            } catch (failure: IOException) {
                State.Failed(failure.message ?: "unreachable", System.currentTimeMillis()).also { _state.value = it }
            } catch (failure: Exception) {
                State.Failed(failure.message ?: "failed", System.currentTimeMillis()).also { _state.value = it }
            }
        }
    }

    private const val RANKINGS_PER_SYNC = 24
    private const val RANKING_PACE_MS = 1_100L
}
