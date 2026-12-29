package com.spacemusic.data.subsonic

import android.content.Context
import com.spacemusic.data.TrackLog
import kotlinx.coroutines.CancellationException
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

/**
 * Fills [SubsonicLibraryCache] from the server, in the background.
 *
 * The whole library — artists, albums, every track's metadata, the starred
 * songs, the playlists, the genres — is read once into the device's storage
 * and refreshed on the listener's schedule, so the app opens on its own
 * library and browsing never waits on the network. The walk is sequential
 * enough to be gentle (three album reads at a time) and incremental (an
 * album whose row is unchanged and whose tracks are all held is not re-read),
 * and it never blocks
 * the screens: they serve the cache, and when this finishes they gain
 * whatever changed.
 *
 * Runs are deduplicated — [start] while one is running joins nothing and
 * starts nothing — and every complete run ends with a timestamp the settings
 * sheet and the auto-scheduler read. A run the server left halfway is not
 * complete: what it read is kept, nothing it could not read is erased, and it
 * is due again as soon as the server is back.
 */
object SubsonicSync {

    private const val TAG = "SpaceMusic"
    private const val LOOK_AGAIN_MS = 15 * 60_000L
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
    @Volatile private var extras: Job? = null

    @Volatile private var periodicity: () -> Int? = { null }

    /** Starts a sync unless one is running. Never blocks; answers immediately. */
    fun start(context: Context) {
        if (running?.isActive == true) return
        // Asked for, so the server is asked — even one that just failed.
        ServerReach.reset()
        running = scope.launch { runCatching { sync(context) } }
    }

    /** [start], when the listener's periodicity says a sync is owed. */
    fun startIfDue(context: Context) {
        val hours = periodicity()
        if (hours != null && due(hours)) start(context)
    }

    /** Waits for the sync that is running, if one is, and for the covers it brings. */
    suspend fun await() {
        running?.join()
        extras?.join()
    }

    /**
     * Syncs when the periodicity says it is due — at app start and looked at
     * every [LOOK_AGAIN_MS] while the process is alive, which is what keeps the
     * hourly one to its hour. [periodicityHours] null means off.
     */
    fun startAuto(context: Context, periodicityHours: () -> Int?) {
        periodicity = periodicityHours
        scope.launch {
            while (true) {
                startIfDue(context)
                delay(LOOK_AGAIN_MS)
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
        val subsonic = SubsonicRepository.client()
        if (subsonic == null) {
            State.Failed("No Subsonic server configured", System.currentTimeMillis()).also { _state.value = it }
        } else {
            fill(subsonic).also { result ->
                // After the library is whole and stamped, and in a job of
                // their own: neither is worth holding a playlist, a first
                // launch or the next sync for.
                if (result is State.Succeeded && extras?.isActive != true) {
                    extras = scope.launch {
                        runCatching { SubsonicCovers.fill(subsonic) }
                            .onFailure { TrackLog.d(TAG, "covers not kept: ${it.message}") }
                        refreshRankings(subsonic)
                    }
                }
            }
        }
    }

    /** Reads the library off [subsonic] into the cache. */
    internal suspend fun fill(subsonic: SubsonicClient): State {
        _state.value = State.Running("Library", 0, 0)
        val result = try {
            walk(subsonic)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            TrackLog.w(TAG, "library sync stopped: ${failure.message}")
            State.Failed(failure.message ?: "unreachable", System.currentTimeMillis())
        }
        _state.value = result
        return result
    }

    private suspend fun walk(subsonic: SubsonicClient): State {
        val startedAt = System.currentTimeMillis()
        // Both halves off the disk before anything is compared with them or
        // written over them: a sync can start before the launch's own load is
        // through, and against an empty memory every album looks unread.
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()

        val (artists, genres) = coroutineScope {
            val a = async { subsonic.artists().flatMap { it.artist } }
            val g = async { runCatching { subsonic.genres() }.getOrNull() }
            a.await() to g.await()?.map { it.value }
        }

        _state.value = State.Running("Albums", 0, 0)
        val previous = SubsonicLibraryCache.cachedAlbums().associateBy { it.id }
        val albums = buildList {
            var offset = 0
            while (true) {
                val page = subsonic.albums(type = "alphabeticalByName", size = 500, offset = offset)
                if (page.isEmpty()) break
                addAll(page)
                offset += page.size
                _state.value = State.Running("Albums", offset, offset + 500)
                if (page.size < 500) break
            }
        }.distinctBy { it.id }
        // A server whose music folder is not mounted, or that is still
        // scanning a fresh database, answers with nothing at all. That is not
        // a reason to erase a library the device holds.
        if (albums.isEmpty() && previous.isNotEmpty()) {
            return State.Failed("The server answered with an empty library", System.currentTimeMillis())
        }

        SubsonicLibraryCache.storeArtists(artists)
        genres?.let { SubsonicLibraryCache.storeGenres(it) }
        // The first sync has nothing to show until this is written. Later
        // ones write it when the tracks are in, so no album is listed that
        // would open empty offline, and a stopped run still knows which rows
        // had changed.
        if (previous.isEmpty()) SubsonicLibraryCache.storeAlbums(albums)

        // One read per album, three at a time, skipping the ones whose row is
        // as it was and whose tracks are all held — judged against the tracks
        // themselves, since a count stored by a run that never got to them
        // agrees with the server and proves nothing.
        fun unread(album: SubsonicAlbum): Boolean {
            val held = SubsonicLibraryCache.songsOfAlbum(album.id)
            return held.size != album.songCount ||
                (previous.isNotEmpty() && previous[album.id]?.withoutRelease() != album.withoutRelease())
        }
        val wanted = albums.filter(::unread)
        var done = albums.size - wanted.size
        _state.value = State.Running("Tracks", done, albums.size)
        val semaphore = Semaphore(3)
        val counter = Any()
        suspend fun read(rows: List<SubsonicAlbum>, counting: Boolean): List<SubsonicAlbum> = coroutineScope {
            rows.map { album ->
                async {
                    semaphore.withPermit {
                        val read = attempt("album ${album.name}") {
                            subsonic.album(album.id)?.song?.let { SubsonicLibraryCache.storeSongs(album.id, it) }
                        }
                        if (counting) synchronized(counter) {
                            done++
                            _state.value = State.Running("Tracks", done, albums.size)
                        }
                        album.takeUnless { read }
                    }
                }
            }.awaitAll().filterNotNull()
        }
        var missed = read(wanted, counting = true)
        // One dropped request in thousands should not cost the album: ask
        // again for whatever failed. The ping settles whether there is still a
        // server to ask, and ends its rest if there is.
        if (missed.isNotEmpty()) {
            subsonic.ping()
            missed = read(missed, counting = false)
            // Gone in the meantime: not complete, and the ping says so.
            if (missed.isNotEmpty()) subsonic.ping()
        }
        // What is still missing is an album this server cannot answer for. Its
        // old row stays, so the next sync sees a difference and asks again.
        val unanswered = missed.mapTo(HashSet()) { it.id }
        if (unanswered.isNotEmpty()) TrackLog.w(TAG, "library sync: ${unanswered.size} albums not answered")
        SubsonicLibraryCache.storeAlbums(albums.map { if (it.id in unanswered) previous[it.id] ?: it else it })
        SubsonicLibraryCache.retainAlbums(albums.mapTo(HashSet()) { it.id })

        // Most days nothing in the library has moved since the last run, and
        // then the rest has nothing to do either.
        val asItWas = wanted.isEmpty() && previous.keys == albums.mapTo(HashSet()) { it.id }

        // The songs just stored consolidate into one file, so the next
        // launch parses the library once rather than per album.
        if (!asItWas || !SubsonicLibraryCache.hasSongsSnapshot()) SubsonicLibraryCache.writeSongsSnapshot()

        val stars = SubsonicRepository.readStarred(subsonic)
        SubsonicRepository.carryStars(subsonic)
        // The starred artists ride along — the Library page's Favorite
        // artists shelf, which the offline page would otherwise drop.
        SubsonicLibraryCache.storeStarredArtists(stars.artist)
        SubsonicLibraryCache.storeStarredAlbums(stars.album)

        val listsBefore = SubsonicLibraryCache.cachedPlaylists().associateBy { it.id }
        val smart = SubsonicLibraryCache.cachedSmartPlaylists().mapTo(HashSet()) { it.id }
        val smartKnown = SubsonicLibraryCache.knowsSmartPlaylists()
        // A smart playlist's songs move with no date to show for it, and any
        // playlist's rows follow the library's.
        fun unmoved(list: SubsonicPlaylist): Boolean =
            asItWas && smartKnown && list.id !in smart && list.changed != null && listsBefore[list.id] == list &&
                SubsonicLibraryCache.songsOfPlaylist(list.id).size == list.songCount
        val lists = subsonic.playlists()
        _state.value = State.Running("Playlists", 0, lists.size)
        var listed = 0
        val listsRead = coroutineScope {
            lists.map { list ->
                async {
                    semaphore.withPermit {
                        val read = unmoved(list) || attempt("playlist ${list.name}") {
                            subsonic.playlist(list.id)?.entry
                                ?.let { SubsonicLibraryCache.storePlaylistSongs(list.id, it) }
                        }
                        synchronized(counter) {
                            listed++
                            _state.value = State.Running("Playlists", listed, lists.size)
                        }
                        read
                    }
                }
            }.awaitAll()
        }
        if (listsRead.any { !it }) subsonic.ping()
        SubsonicLibraryCache.storePlaylists(lists)
        SubsonicLibraryCache.retainPlaylists(lists.mapTo(HashSet()) { it.id })

        SubsonicLibraryCache.markSynced(startedAt)
        return State.Succeeded(startedAt, SubsonicLibraryCache.cachedSongs().size, albums.size)
    }

    /** Whether [block] went through; what stopped it is only worth a line. */
    private suspend fun attempt(what: String, block: suspend () -> Unit): Boolean =
        try {
            block()
            true
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            TrackLog.d(TAG, "$what skipped: ${failure.message}")
            false
        }

    /**
     * The popularity rankings an artist page opens on: refreshed for a bounded
     * batch each sync — the artists with no ranking yet first, then the
     * stalest — so the library fills ahead of the listener reaching any given
     * page instead of every page opening on a fetch.
     */
    private suspend fun refreshRankings(subsonic: SubsonicClient) {
        val serverKey = SubsonicRepository.activeSource()?.config?.id.orEmpty()
        val ranked = SubsonicLibraryCache.cachedAlbums()
            .filter { it.artistId != null && it.artist.isNotBlank() }
            .associate { it.artistId.orEmpty() to it.artist }
        val candidates = ranked.entries
            .map { (id, name) ->
                val age = SubsonicLibraryCache.ytArtistOf(id)?.fetchedAt ?: 0L
                Triple(id, name, age)
            }
            .filter { System.currentTimeMillis() - it.third > RANKING_FRESH_MS }
            .sortedBy { it.third }
            .take(RANKINGS_PER_SYNC)
        for ((id, name, _) in candidates) {
            runCatching {
                SubsonicRepository.artistMetadata(SubsonicArtist(id = id, name = name), subsonic, serverKey)
            }
            delay(RANKING_PACE_MS)
        }
    }

    private const val RANKINGS_PER_SYNC = 24
    private const val RANKING_PACE_MS = 1_100L

    /** What an artist is known for hardly moves in this long, and their page asks again when opened. */
    private const val RANKING_FRESH_MS = 14 * 86_400_000L
}
