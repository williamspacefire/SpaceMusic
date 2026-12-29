package com.spacemusic.data.subsonic

import android.content.Context
import com.spacemusic.data.TrackLog
import com.spacemusic.data.model.KeyedMix
import com.spacemusic.data.model.MoodGenreSection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.spacemusic.data.model.TopPick
import com.spacemusic.data.smartplaylist.SmartPlaylistRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * The listener's library, kept on the device.
 *
 * The app spoke to the server for every screen, so each one loaded at the
 * server's pace and none worked without it. This is the floor the screens
 * stand on: artists, albums, every track's metadata, the starred songs and
 * the playlists, written as JSON under [folder] and held in memory once read.
 * [SubsonicSync] fills it; the browsable surfaces read it first and reach the
 * server to refresh, so a cold open draws from disk and a dead server costs
 * nothing but freshness.
 *
 * Cover art rides with it by a different door: cover URLs are minted with a
 * stable salt (see [SubsonicClient.coverArtUrl]), so the image loader's disk
 * cache holds what has been displayed and a URL from this metadata keeps
 * working offline. Songs are stored per album, so a sync writes its
 * increments without rewriting the whole library.
 */
object SubsonicLibraryCache {

    /** One star given ([starred]) or taken on this device, for the server to be told of. */
    @Serializable
    data class StarWrite(
        val videoId: String,
        val trackId: String,
        val starred: Boolean,
        val row: SubsonicSong? = null,
    )

    /**
     * A starred song the server's list came back without, and nobody here
     * unstarred. Either its star was taken away in another player, or the file
     * was replaced: a better copy of an album is new songs to the server, and
     * the stars stay with the old ones. The next whole read of the library
     * tells which — see [carryStars].
     */
    @Serializable
    data class LostStar(
        val row: SubsonicSong,
        /** The library was read since, and the song is not in it any more. */
        val gone: Boolean = false,
        /** The song that took its place. */
        val movedTo: String? = null,
        /** False once the listener took the star off what is left of it on the device. */
        val on: Boolean = true,
    )

    private const val TAG = "SpaceMusic"
    private val json = Json { ignoreUnknownKeys = true }

    private lateinit var folder: File
    private val lock = Mutex()
    private val songsLock = Mutex()

    @Volatile private var artists: List<SubsonicArtist> = emptyList()
    @Volatile private var albums: List<SubsonicAlbum> = emptyList()
    // Concurrent maps: a sync in the background adds to these while the
    // screens read them, and a plain HashMap iterated during a write is a
    // crash — the one that took the home feed down when it was opened
    // mid-sync.
    private val songsByAlbum = java.util.concurrent.ConcurrentHashMap<String, List<SubsonicSong>>()
    @Volatile private var starred: List<SubsonicSong> = emptyList()
    @Volatile private var starredAlbums: List<SubsonicAlbum> = emptyList()
    @Volatile private var starredArtists: List<SubsonicArtist> = emptyList()
    /** Held for every change to the starred songs in memory; never across a disk write. */
    private val starLock = Any()
    /** Stars given or taken on this device that the server has not taken yet, by raw track id. */
    private var pendingStars: Map<String, StarWrite> = emptyMap()
    /** Those it took, with when: a list it was asked for before that does not know of them. */
    private var settledStars: Map<String, Pair<StarWrite, Long>> = emptyMap()
    /** See [LostStar], by raw track id. */
    private var lostStars: Map<String, LostStar> = emptyMap()
    /** When the starred list in hand was asked for, so an older answer cannot replace it. */
    private var starredAskedAt = 0L
    private val _starredTracks = MutableStateFlow<Set<String>>(emptySet())
    /**
     * The raw ids of every starred song: the server's list with what was
     * tapped on this device since laid over it. The one record every star in
     * the app is drawn from — see [com.spacemusic.data.Favorites].
     */
    val starredTracks: StateFlow<Set<String>> = _starredTracks.asStateFlow()
    // The albums and artists as plain id sets, for the reads that only ask
    // "is this one starred?" and must not scan.
    @Volatile private var starredAlbumIds: Set<String> = emptySet()
    @Volatile private var starredArtistIds: Set<String> = emptySet()
    /**
     * Bumped whenever the starred stores change — the disk load, the sync's
     * fill, a splice after a toggle. The sets above are volatile fields a
     * composable cannot subscribe to, which is exactly how the player's heart
     * and the artist page once went stale while the notification (which
     * reads the set on every repaint) showed the star: the sync filled the
     * cache and told nobody. Every surface that paints stars collects one of
     * these to know the store it reads has moved.
     */
    val starredChanged = MutableStateFlow(0)
    val starredArtistsChanged = MutableStateFlow(0)
    @Volatile private var playlists: List<SubsonicPlaylist> = emptyList()
    /** The server's smart playlists as its own API last described them — see `SmartPlaylists`. */
    @Volatile private var smartPlaylists: List<SmartPlaylistRecord> = emptyList()
    private val songsByPlaylist = java.util.concurrent.ConcurrentHashMap<String, List<SubsonicSong>>()
    @Volatile private var genres: List<String> = emptyList()
    @Volatile private var topPicks: List<TopPick> = emptyList()
    private val ytArtists = java.util.concurrent.ConcurrentHashMap<String, YtArtistMeta>()
    @Volatile private var aiPlaylists: List<AiPlaylist> = emptyList()
    @Volatile private var generatedPlaylists: List<GeneratedPlaylist> = emptyList()
    @Volatile private var mixesPages: List<MixesPage> = emptyList()
    @Volatile private var explorePages: List<ExplorePage> = emptyList()
    @Volatile private var mixAnswers: List<MixAnswer> = emptyList()
    @Volatile private var mixHistory: List<MixRotation.Served> = emptyList()
    @Volatile private var loaded = false
    @Volatile private var songsLoaded = false

    private val albumsFile get() = File(folder, "albums.json")
    private val artistsFile get() = File(folder, "artists.json")
    private val starredFile get() = File(folder, "starred.json")
    private val pendingStarsFile get() = File(folder, "pending-stars.json")
    private val lostStarsFile get() = File(folder, "lost-stars.json")
    private val starredArtistsFile get() = File(folder, "starred-artists.json")
    private val starredAlbumsFile get() = File(folder, "starred-albums.json")
    private val playlistsFile get() = File(folder, "playlists.json")
    private val smartPlaylistsFile get() = File(folder, "smart-playlists.json")
    private val genresFile get() = File(folder, "genres.json")
    private val topPicksFile get() = File(folder, "top-picks.json")
    private val ytArtistsFile get() = File(folder, "yt-artists.json")
    private val aiPlaylistsFile get() = File(folder, "ai-playlists.json")
    private val generatedPlaylistsFile get() = File(folder, "generated-playlists.json")
    private val mixesPageFile get() = File(folder, "mixes-page.json")
    private val explorePageFile get() = File(folder, "explore-page.json")
    private val mixAnswersFile get() = File(folder, "mix-answers.json")
    private val mixHistoryFile get() = File(folder, "mix-history.json")
    private val songsFolder get() = File(folder, "songs")
    private val songsSnapshotFile get() = File(folder, "songs.json")
    private val playlistSongsFolder get() = File(folder, "playlists-songs")

    /** When the cache was last filled, in epoch millis — 0 for never. */
    @Volatile var lastSyncAt: Long = 0L
        private set

    fun init(context: Context) = open(File(context.filesDir, "subsonic-library"))

    /** [init], on any directory, holding nothing until it is loaded — a launch, as far as the cache can tell. */
    internal fun open(directory: File) {
        folder = directory.apply { mkdirs() }
        loaded = false
        songsLoaded = false
        artists = emptyList()
        albums = emptyList()
        playlists = emptyList()
        synchronized(starLock) {
            starred = emptyList()
            pendingStars = emptyMap()
            settledStars = emptyMap()
            lostStars = emptyMap()
            starredAskedAt = 0L
            _starredTracks.value = emptySet()
        }
        starredAlbums = emptyList()
        starredAlbumIds = emptySet()
        starredArtists = emptyList()
        starredArtistIds = emptySet()
        songsByAlbum.clear()
        songsByPlaylist.clear()
        mixAnswers = emptyList()
        mixHistory = emptyList()
        songsMoved()
        lastSyncAt = File(folder, "last-sync").let { marker ->
            // Any value that is not a sane epoch millis — one an earlier
            // build wrote as something else — reads as never.
            marker.takeIf { it.exists() }
                ?.readText()
                ?.trim()
                ?.toLongOrNull()
                ?.takeIf { it in 1_000_000_000_000L..9_999_999_999_999L }
                ?: 0L
        }
    }

    /**
     * Reads what is on disk into memory, once, off the main thread.
     *
     * Everything here but the songs: the metadata files are one or two reads
     * each and this is what Home first draws on, so they load alone and fast.
     * The songs — a directory of one file per album, or their consolidated
     * snapshot — are the heavy half; see [ensureSongsLoaded].
     */
    suspend fun ensureLoaded() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (loaded || !::folder.isInitialized) return@withLock
            // Each file on its own: one that cannot be read costs what it
            // held and nothing else. Read as one block, a single truncated
            // file used to leave the whole library unloaded — empty screens
            // over a full disk.
            readList(artistsFile, SubsonicArtist.serializer())?.let { artists = it }
            readList(albumsFile, SubsonicAlbum.serializer())?.let { albums = it }
            val waiting = readList(pendingStarsFile, StarWrite.serializer()).orEmpty()
            val lost = readList(lostStarsFile, LostStar.serializer()).orEmpty()
            readList(starredFile, SubsonicSong.serializer()).orEmpty().let { rows ->
                synchronized(starLock) {
                    pendingStars = waiting.associateBy { it.trackId } + pendingStars
                    lostStars = lost.associateBy { it.row.id } + lostStars
                    publishStars(rows)
                }
                starredChanged.value += 1
            }
            readList(starredArtistsFile, SubsonicArtist.serializer())?.let { rows ->
                starredArtists = rows
                starredArtistIds = rows.map { it.id }.toSet()
                starredArtistsChanged.value += 1
            }
            readList(starredAlbumsFile, SubsonicAlbum.serializer())?.let { rows ->
                starredAlbums = rows
                starredAlbumIds = rows.map { it.id }.toSet()
                starredChanged.value += 1
            }
            readList(playlistsFile, SubsonicPlaylist.serializer())?.let { playlists = it }
            readList(genresFile, String.serializer())?.let { genres = it }
            readList(topPicksFile, TopPick.serializer())?.let { topPicks = it }
            readList(ytArtistsFile, YtArtistMeta.serializer())?.forEach { ytArtists[it.artistId] = it }
            readList(aiPlaylistsFile, AiPlaylist.serializer())?.let { aiPlaylists = it }
            readList(generatedPlaylistsFile, GeneratedPlaylist.serializer())?.let { generatedPlaylists = it }
            readList(mixesPageFile, MixesPage.serializer())?.let { mixesPages = it }
            readList(explorePageFile, ExplorePage.serializer())?.let { explorePages = it }
            readList(mixAnswersFile, MixAnswer.serializer())?.let { mixAnswers = it }
            readList(mixHistoryFile, MixRotation.Served.serializer())?.let { mixHistory = it }
            readList(smartPlaylistsFile, SmartPlaylistRecord.serializer())?.let { smartPlaylists = it }
            jsonFiles(playlistSongsFolder).forEach { file ->
                readList(file, SubsonicSong.serializer())?.let { songsByPlaylist[file.nameWithoutExtension] = it }
            }
            loaded = true
        }
    }

    /**
     * Reads the songs into memory, once, off the main thread.
     *
     * The consolidated snapshot ([writeSongsSnapshot], rewritten at the end
     * of every sync) is one read for the whole library. Over it go the
     * per-album files it does not account for: the ones written since, by a
     * sync that was stopped before its end or an album page read live, and
     * all of them when there is no snapshot or it cannot be read.
     */
    suspend fun ensureSongsLoaded() = withContext(Dispatchers.IO) {
        songsLock.withLock { loadSongs() }
    }

    /** [ensureSongsLoaded]'s body; [songsLock] is held. */
    private fun loadSongs() {
        if (songsLoaded || !::folder.isInitialized) return
        val snapshot = readList(songsSnapshotFile, SubsonicSong.serializer())
            ?.groupBy { it.albumId.orEmpty() }
            .orEmpty()
        val snapshotAt = if (snapshot.isEmpty()) 0L else songsSnapshotFile.lastModified()
        val inSnapshot = snapshot.keys.mapTo(HashSet()) { it.urlSafe() }
        songsByAlbum.putAll(snapshot)
        jsonFiles(songsFolder)
            .filter { it.lastModified() >= snapshotAt || it.nameWithoutExtension !in inSnapshot }
            .forEach { file ->
                val rows = readList(file, SubsonicSong.serializer()) ?: return@forEach
                rows.firstOrNull()?.albumId?.let { songsByAlbum[it] = rows }
            }
        songsLoaded = true
        songsMoved()
    }

    /** Whether [writeSongsSnapshot] has ever been through. */
    internal fun hasSongsSnapshot(): Boolean = songsSnapshotFile.isFile

    /**
     * Writes every song the cache holds as one file, so the next launch reads
     * the library in a single parse instead of one per album. Called at the
     * end of a sync, when the per-album writes are done. Loads what is on disk
     * first: written from a half-filled memory, the snapshot would drop every
     * album that had not been read back yet.
     */
    suspend fun writeSongsSnapshot() = withContext(Dispatchers.IO) {
        songsLock.withLock {
            loadSongs()
            write(songsSnapshotFile, encode(cachedSongs(), SubsonicSong.serializer()))
        }
    }

    /** The rows of one stored list, or null when there is no such file or it cannot be read. */
    private fun <T> readList(file: File, serializer: kotlinx.serialization.KSerializer<T>): List<T>? {
        if (!file.exists()) return null
        return runCatching { json.decodeFromString(ListSerializer(serializer), file.readText()) }
            .onFailure { TrackLog.w(TAG, "library cache: ${file.name} unreadable: ${it.message}") }
            .getOrNull()
    }

    private fun jsonFiles(folder: File): List<File> =
        folder.listFiles().orEmpty().filter { it.extension == "json" }

    /**
     * Replaces [file] whole or not at all. The text goes to a file beside it
     * which then takes its name, so a process killed mid-write — Android does
     * that to a background sync freely — leaves the previous copy, never half
     * of the new one. [flush] forces it to the disk first, against the phone
     * itself going off; the per-album files go without, being thousands and
     * read again by the next sync if one is lost.
     */
    private fun write(file: File, text: String, flush: Boolean = true) {
        file.parentFile?.mkdirs()
        val pending = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(pending).use { out ->
            out.write(text.toByteArray())
            if (flush) out.fd.sync()
        }
        if (!pending.renameTo(file)) throw IOException("could not replace ${file.name}")
    }

    private inline fun <reified T> encode(list: List<T>, serializer: kotlinx.serialization.KSerializer<T>): String =
        json.encodeToString(ListSerializer(serializer), list)

    suspend fun storeArtists(rows: List<SubsonicArtist>) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (rows.isNotEmpty() && artists == rows) return@withLock
            artists = rows
            write(artistsFile, encode(rows, SubsonicArtist.serializer()))
        }
    }

    suspend fun storeAlbums(rows: List<SubsonicAlbum>) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (rows.isNotEmpty() && albums == rows) return@withLock
            albums = rows
            write(albumsFile, encode(rows, SubsonicAlbum.serializer()))
        }
    }

    /** Stores one album's tracks; the album's own row rides along if it changed. */
    suspend fun storeSongs(albumId: String, rows: List<SubsonicSong>) = withContext(Dispatchers.IO) {
        songsLock.withLock {
            // Loaded first, or the load that follows would put the older copy
            // back over this one.
            loadSongs()
            // Filed under the album it was asked for: the snapshot regroups by
            // this field, and a row without it would come back belonging to none.
            val filed = rows.map { if (it.albumId == albumId) it else it.copy(albumId = albumId) }
            if (songsByAlbum[albumId] == filed) return@withLock
            songsByAlbum[albumId] = filed
            songsMoved()
            write(songsFileOf(albumId), encode(filed, SubsonicSong.serializer()), flush = false)
        }
    }

    /** Drops the tracks of every album not in [ids] — the ones the server no longer has. */
    suspend fun retainAlbums(ids: Set<String>) = withContext(Dispatchers.IO) {
        songsLock.withLock {
            loadSongs()
            if (songsByAlbum.keys.retainAll(ids)) songsMoved()
            val files = ids.mapTo(HashSet()) { songsFileOf(it).name }
            jsonFiles(songsFolder).forEach { if (it.name !in files) it.delete() }
        }
    }

    /** The playlists' twin of [retainAlbums]. */
    suspend fun retainPlaylists(ids: Set<String>) = withContext(Dispatchers.IO) {
        lock.withLock {
            val names = ids.mapTo(HashSet()) { it.urlSafe() }
            songsByPlaylist.keys.retainAll(names)
            jsonFiles(playlistSongsFolder).forEach { if (it.nameWithoutExtension !in names) it.delete() }
        }
    }

    private fun songsFileOf(albumId: String) = File(songsFolder, "${albumId.urlSafe()}.json")

    /**
     * Takes in the server's starred list, as it was when asked at [askedAt].
     *
     * What was tapped on this device wins over it where the list cannot know
     * yet: a star still waiting to be sent, or one the server took while the
     * list was on its way. Stored as it came, such a list used to put a star
     * out that had just been given.
     */
    suspend fun storeStarred(
        rows: List<SubsonicSong>,
        askedAt: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        lock.withLock {
            val asItWas = synchronized(starLock) {
                if (askedAt < starredAskedAt) return@withLock
                val before = Triple(starred, _starredTracks.value, lostStars)
                starredAskedAt = askedAt
                settledStars = settledStars.filterValues { (_, at) -> at >= askedAt }
                noteLost(rows)
                publishStars(rows)
                before == Triple(starred, _starredTracks.value, lostStars)
            }
            // The same stars: nothing to write, and no page to draw again.
            if (!asItWas || !starredFile.isFile) writeStars()
        }
    }

    /**
     * Gives or takes one song's star on this device, at once and for good: it
     * is on disk as owed to the server when this returns, and [settleStar] or
     * [refuseStar] is the server's answer. [row] is the song's own row, which
     * the starred list is made of; without one the star shows all the same,
     * and the song joins the list with the server's next answer.
     */
    suspend fun markStar(videoId: String, trackId: String, starredNow: Boolean, row: SubsonicSong?) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                synchronized(starLock) {
                    val known = row ?: starred.firstOrNull { it.id == trackId }
                    pendingStars = pendingStars + (trackId to StarWrite(videoId, trackId, starredNow, known))
                    settledStars = settledStars - trackId
                    publishStars(starred)
                }
                writeStars()
            }
        }

    /** The stars still owed to the server, oldest first. */
    fun pendingStars(): List<StarWrite> = synchronized(starLock) { pendingStars.values.toList() }

    /** The server took [write]. A tap made since is still owed. */
    suspend fun settleStar(write: StarWrite) = withContext(Dispatchers.IO) {
        lock.withLock {
            synchronized(starLock) {
                if (pendingStars[write.trackId] != write) return@withLock
                pendingStars = pendingStars - write.trackId
                settledStars = settledStars + (write.trackId to (write to System.currentTimeMillis()))
                publishStars(starred)
            }
            writeStars()
        }
    }

    /** The server will never take [write] — the song is gone, say — so the star goes back to what it was. */
    suspend fun refuseStar(write: StarWrite) = withContext(Dispatchers.IO) {
        lock.withLock {
            synchronized(starLock) {
                if (pendingStars[write.trackId] != write) return@withLock
                pendingStars = pendingStars - write.trackId
                publishStars(starred.with(write.copy(starred = !write.starred)))
            }
            writeStars()
        }
    }

    /** Notes the starred songs that [rows], the server's new list, came back without; [starLock] is held. */
    private fun noteLost(rows: List<SubsonicSong>) {
        val ids = rows.mapTo(HashSet()) { it.id }
        lostStars = lostStars - ids
        // Nothing in common is another server or account, not a lost song.
        if (starred.none { it.id in ids }) return
        lostStars = lostStars + starred
            .filter { it.id !in ids && it.id !in pendingStars && it.id !in settledStars }
            .associate { it.id to LostStar(it) }
    }

    /**
     * Settles what became of the [LostStar]s, once the library has been read
     * whole: one still in it had its star taken away elsewhere and is let go;
     * one replaced by a new copy hands its star on. [downloaded] are songs
     * saved for being starred, by the ids they had then, which is how a star
     * lost before any of this was noted is found again.
     *
     * @return the new copies, to be starred on the server.
     */
    suspend fun carryStars(downloaded: List<SubsonicSong>): List<SubsonicSong> = withContext(Dispatchers.IO) {
        lock.withLock {
            val library = index().byId
            if (library.isEmpty()) return@withLock emptyList()
            synchronized(starLock) {
                val known = starred.mapTo(HashSet()) { it.id }
                val wanted = downloaded.filter { it.id !in lostStars && it.id !in library && it.id !in known }
                    .associate { it.id to LostStar(it) } + lostStars.filterKeys { it !in library }
                if (wanted.isEmpty() && lostStars.isEmpty()) return@withLock emptyList()
                val byTitle = library.values.groupBy { it.title.sameName() }
                lostStars = wanted.mapValues { (_, lost) ->
                    val moved = lost.movedTo
                        ?: if (lost.on) successorOf(lost.row, byTitle[lost.row.title.sameName()].orEmpty())?.id else null
                    lost.copy(gone = true, movedTo = moved)
                }
                publishStars(starred)
                // Only those that found their copy just now: a star the
                // listener took off the copy since is not given back.
                lostStars.values
                    .filter { it.movedTo != null && wanted.getValue(it.row.id).movedTo == null }
                    .mapNotNull { library[it.movedTo] }
                    .filter { it.id !in known }
                    .distinctBy { it.id }
            }.also { writeStars() }
        }
    }

    /**
     * The song among [sameTitle] that took [old]'s place: the file at the same
     * path, or the same song on the same album by the same artist. Nothing
     * where that leaves a choice — the same song on another album is another
     * song, and the listener may well have starred only the one.
     */
    private fun successorOf(old: SubsonicSong, sameTitle: List<SubsonicSong>): SubsonicSong? {
        val path = old.path?.substringBeforeLast('.')
        sameTitle.firstOrNull { path != null && it.path?.substringBeforeLast('.') == path }?.let { return it }
        val album = old.album?.sameName() ?: return null
        val artist = old.artist?.leadArtist()
        val same = sameTitle.filter { it.album?.sameName() == album && it.artist?.leadArtist() == artist }
        return same.singleOrNull() ?: same.singleOrNull { it.track == old.track && it.discNumber == old.discNumber }
    }

    private fun String.sameName(): String = fold().replace('’', '\'').trim()

    /** The first credited name: a new copy often spells the guests another way. */
    private fun String.leadArtist(): String = sameName().split(GUESTS, limit = 2).first().trim()

    private val GUESTS = Regex("\\s+(?:feat\\.?|featuring|ft\\.?)\\s+|\\s*[,;&/•]\\s*")

    /** The id a song goes by now, where it was replaced by a new copy. */
    fun currentId(trackId: String): String = synchronized(starLock) { followed(trackId) }

    private fun followed(trackId: String): String {
        var id = trackId
        // Replaced more than once, perhaps; never round in circles.
        repeat(lostStars.size) { id = lostStars[id]?.movedTo ?: return id }
        return id
    }

    /** Sets the star of a song the server no longer has, which only this device can hold; false for any other. */
    suspend fun markLost(trackId: String, starredNow: Boolean): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            synchronized(starLock) {
                val lost = lostStars[trackId]?.takeIf { it.gone && it.movedTo == null } ?: return@withLock false
                lostStars = lostStars + (trackId to lost.copy(on = starredNow))
                publishStars(starred)
            }
            writeStars()
            true
        }
    }

    /** Sets the starred songs from [rows] and this device's own taps; [starLock] is held. */
    private fun publishStars(rows: List<SubsonicSong>) {
        val taps = settledStars.values.map { it.first } + pendingStars.values
        val next = taps.fold(rows) { list, tap -> list.with(tap) }
        starred = next
        _starredTracks.value = buildSet {
            next.mapTo(this) { it.id }
            // One whose row is not known yet is starred all the same.
            taps.forEach { if (it.starred) add(it.trackId) }
            // A download made before its song was replaced goes by the old id,
            // and has the star of the copy the server holds now.
            for (lost in lostStars.values) {
                val now = followed(lost.row.id)
                if (now != lost.row.id && now in this || lostStars[now]?.let { it.gone && it.on } == true) add(lost.row.id)
            }
        }
    }

    /** This starred list, newest first, with one tap laid over it. */
    private fun List<SubsonicSong>.with(tap: StarWrite): List<SubsonicSong> = when {
        !tap.starred -> filterNot { it.id == tap.trackId }
        tap.row == null || any { it.id == tap.trackId } -> this
        else -> listOf(tap.row) + this
    }

    /** Puts the starred songs and what is owed on disk, and says they moved; [lock] is held. */
    private fun writeStars() {
        val (rows, waiting, lost) = synchronized(starLock) {
            Triple(starred, pendingStars.values.toList(), lostStars.values.toList())
        }
        // What is owed first: it is what cannot be asked for again.
        write(pendingStarsFile, encode(waiting, StarWrite.serializer()))
        write(lostStarsFile, encode(lost, LostStar.serializer()))
        write(starredFile, encode(rows, SubsonicSong.serializer()))
        starredChanged.value += 1
    }

    /** The server's starred artists — the Library page's Favorite artists shelf, offline too. */
    suspend fun storeStarredArtists(rows: List<SubsonicArtist>) = withContext(Dispatchers.IO) {
        lock.withLock {
            val ids = rows.map { it.id }.toSet()
            // As it was, down to what was tapped since: nothing to write, and
            // no page to draw again.
            if (rows.isNotEmpty() && starredArtists == rows && starredArtistIds == ids) return@withLock
            starredArtists = rows
            starredArtistIds = ids
            write(starredArtistsFile, encode(rows, SubsonicArtist.serializer()))
            starredArtistsChanged.value += 1
        }
    }

    /** The server's starred albums — the Library page's Favorite albums shelf, offline too. */
    suspend fun storeStarredAlbums(rows: List<SubsonicAlbum>) = withContext(Dispatchers.IO) {
        lock.withLock {
            val ids = rows.map { it.id }.toSet()
            if (rows.isNotEmpty() && starredAlbums == rows && starredAlbumIds == ids) return@withLock
            starredAlbums = rows
            starredAlbumIds = ids
            write(starredAlbumsFile, encode(rows, SubsonicAlbum.serializer()))
            starredChanged.value += 1
        }
    }

    /**
     * Splices one starred album in or out in place, after a toggle the server
     * accepted. [row] is the
     * album's own row when star is adding it; a null row on star leaves the
     * write to the next sync rather than store a stub.
     */
    suspend fun spliceStarredAlbum(starredNow: Boolean, albumId: String, row: SubsonicAlbum?) = withContext(Dispatchers.IO) {
        lock.withLock {
            val next = if (starredNow) {
                val toAdd = row ?: return@withLock
                listOf(toAdd) + starredAlbums.filterNot { it.id == albumId }
            } else {
                starredAlbums.filterNot { it.id == albumId }
            }
            starredAlbums = next
            starredAlbumIds = next.map { it.id }.toSet()
            write(starredAlbumsFile, encode(next, SubsonicAlbum.serializer()))
            starredChanged.value += 1
        }
    }

    /** The artist-sized twin of [spliceStarredAlbum], same contract. */
    suspend fun spliceStarredArtist(starredNow: Boolean, artistId: String, row: SubsonicArtist?) = withContext(Dispatchers.IO) {
        lock.withLock {
            val next = if (starredNow) {
                val toAdd = row ?: return@withLock
                listOf(toAdd) + starredArtists.filterNot { it.id == artistId }
            } else {
                starredArtists.filterNot { it.id == artistId }
            }
            starredArtists = next
            starredArtistIds = next.map { it.id }.toSet()
            write(starredArtistsFile, encode(next, SubsonicArtist.serializer()))
            starredArtistsChanged.value += 1
        }
    }

    /** Whether one of the cache's server's tracks is starred, by its raw track id. */
    fun isTrackStarred(trackId: String): Boolean = trackId in starredTracks.value

    /** Whether one of the cache's server's artists is starred, by its raw artist id. */
    fun isArtistStarred(artistId: String): Boolean = artistId in starredArtistIds

    /** Whether one of the cache's server's albums is starred, by its raw album id. */
    fun isAlbumStarred(albumId: String): Boolean = albumId in starredAlbumIds

    suspend fun storePlaylists(rows: List<SubsonicPlaylist>) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (rows.isNotEmpty() && playlists == rows) return@withLock
            playlists = rows
            write(playlistsFile, encode(rows, SubsonicPlaylist.serializer()))
        }
    }

    /**
     * The server's smart playlists as its own API last listed them. The
     * Subsonic list cannot say which playlists are smart, so without this the
     * Library would forget it whenever the server can't be asked.
     */
    suspend fun storeSmartPlaylists(rows: List<SmartPlaylistRecord>) = withContext(Dispatchers.IO) {
        lock.withLock {
            smartPlaylists = rows
            write(smartPlaylistsFile, encode(rows, SmartPlaylistRecord.serializer()))
        }
    }

    suspend fun storePlaylistSongs(playlistId: String, rows: List<SubsonicSong>) = withContext(Dispatchers.IO) {
        lock.withLock {
            // Keyed as the file is named, which is all the load has to go by.
            val name = playlistId.urlSafe()
            if (songsByPlaylist[name] == rows) return@withLock
            songsByPlaylist[name] = rows
            write(File(playlistSongsFolder, "$name.json"), encode(rows, SubsonicSong.serializer()), flush = false)
        }
    }

    suspend fun storeGenres(values: List<String>) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (values.isNotEmpty() && genres == values) return@withLock
            genres = values
            write(genresFile, encode(values, String.serializer()))
        }
    }

    /**
     * The last Top Picks row the server answered with, so the shelf opens
     * before the server does and stands in when it never answers. Replaced
     * by every successful read, whatever rotation named it.
     */
    suspend fun storeTopPicks(rows: List<TopPick>) = withContext(Dispatchers.IO) {
        lock.withLock {
            topPicks = rows
            write(topPicksFile, encode(rows, TopPick.serializer()))
        }
    }

    fun cachedTopPicks(): List<TopPick> = topPicks

    /**
     * What YouTube says about one library artist: which of the server's own
     * tracks are its popular ones, in YouTube's order, plus the page's
     * counts and words — so an artist page opens ranked from the cache and
     * the network only refreshes it. [popularIds] are the server's track ids.
     */
    @Serializable
    data class YtArtistMeta(
        val artistId: String,
        val popularIds: List<String> = emptyList(),
        val thumbnailUrl: String? = null,
        val description: String? = null,
        val monthlyListenerCount: String? = null,
        /** When the ranking was fetched — the sync refreshes the oldest first. */
        val fetchedAt: Long = 0L,
    )

    suspend fun storeYtArtist(meta: YtArtistMeta) = withContext(Dispatchers.IO) {
        lock.withLock {
            ytArtists[meta.artistId] = meta
            write(ytArtistsFile, encode(ytArtists.values.toList(), YtArtistMeta.serializer()))
        }
    }

    fun ytArtistOf(artistId: String): YtArtistMeta? = ytArtists[artistId]

    /**
     * One day's AI-made playlists — the titles AudioMuse's own LLM invented
     * and the tracks it gathered for each, stored whole so the day's cards
     * open without the network and the day is generated exactly once.
     */
    @Serializable
    data class AiPlaylist(
        val day: Long,
        val index: Int,
        val title: String,
        val songs: List<SubsonicSong> = emptyList(),
        /** Built from the server's own accounting — no AudioMuse made it, and nothing names it as such. */
        val local: Boolean = false,
    )

    /**
     * Stores one day's rows, keeping the days around it: a generation that
     * fails or never runs leaves the last one standing, and the shelf shows
     * it until a new day lands. Days older than two behind [day] are pruned.
     */
    suspend fun storeAiPlaylists(day: Long, rows: List<AiPlaylist>) = withContext(Dispatchers.IO) {
        lock.withLock {
            val others = aiPlaylists
                .filterNot { it.day == day }
                .filter { it.day >= day - 2 }
            aiPlaylists = (others + rows).sortedBy { it.day * 100 + it.index }
            write(aiPlaylistsFile, encode(aiPlaylists, AiPlaylist.serializer()))
        }
    }

    fun aiPlaylistsOf(day: Long): List<AiPlaylist> = aiPlaylists.filter { it.day == day }

    /**
     * The newest day's rows up to [before] — what the shelf shows while
     * today's generation has not landed (or failed: the server may be down,
     * the AI may not answer — the last one stands until one does).
     */
    fun latestAiPlaylists(before: Long): List<AiPlaylist>? {
        val days = aiPlaylists.map { it.day }.filter { it <= before }.distinct().sorted()
        return days.lastOrNull()?.let { d -> aiPlaylists.filter { it.day == d } }
    }

    /** How many on-demand generations the cache keeps before the oldest falls off. */
    private const val GENERATED_KEEP = 20

    /**
     * One playlist a creation flow produced on demand — the prompt playlist
     * is the one, and the only, generation too slow to re-run on a page
     * open. Stored whole, so its page opens (and its + saves) without
     * re-asking the LLM pipeline, whose answer would not be the same
     * playlist twice anyway.
     */
    @Serializable
    data class GeneratedPlaylist(
        val id: String,
        val title: String,
        val createdAt: Long = 0L,
        val songs: List<SubsonicSong> = emptyList(),
    )

    suspend fun storeGeneratedPlaylist(playlist: GeneratedPlaylist) = withContext(Dispatchers.IO) {
        lock.withLock {
            generatedPlaylists = (listOf(playlist) + generatedPlaylists.filterNot { it.id == playlist.id })
                .take(GENERATED_KEEP)
            write(generatedPlaylistsFile, encode(generatedPlaylists, GeneratedPlaylist.serializer()))
        }
    }

    fun generatedPlaylistOf(id: String): GeneratedPlaylist? =
        generatedPlaylists.firstOrNull { it.id == id }

    /** How many days of built pages stay on disk. */
    private const val PAGE_DAYS_KEEP = 3

    /** How many mix answers stay on disk before the oldest falls off. */
    private const val MIX_ANSWERS_KEEP = 40

    /**
     * The Radio page as it was last built, keyed by the day its rotation seed
     * built it — the page opens from here and the network refreshes over it,
     * so the tab never draws a skeleton where its last self stood. The mixes
     * rotate daily by design, so a page from another day is the previous
     * day's turn, shown until today's lands.
     */
    @Serializable
    data class MixesPage(val day: Long, val rows: List<KeyedMix> = emptyList())

    suspend fun storeMixesPage(page: MixesPage) = withContext(Dispatchers.IO) {
        lock.withLock {
            mixesPages = (listOf(page) + mixesPages.filterNot { it.day == page.day })
                .sortedByDescending { it.day }
                .take(PAGE_DAYS_KEEP)
            write(mixesPageFile, encode(mixesPages, MixesPage.serializer()))
        }
    }

    fun mixesPageOf(day: Long): MixesPage? = mixesPages.firstOrNull { it.day == day }

    /** The newest stored page up to [before] — yesterday's turn, when today's never landed. */
    fun latestMixesPage(before: Long): MixesPage? =
        mixesPages.filter { it.day <= before }.maxByOrNull { it.day }

    /** The Explore page's snapshot, keyed and read exactly like [MixesPage]. */
    @Serializable
    data class ExplorePage(val day: Long, val rows: List<MoodGenreSection> = emptyList())

    suspend fun storeExplorePage(page: ExplorePage) = withContext(Dispatchers.IO) {
        lock.withLock {
            explorePages = (listOf(page) + explorePages.filterNot { it.day == page.day })
                .sortedByDescending { it.day }
                .take(PAGE_DAYS_KEEP)
            write(explorePageFile, encode(explorePages, ExplorePage.serializer()))
        }
    }

    fun explorePageOf(day: Long): ExplorePage? = explorePages.firstOrNull { it.day == day }

    fun latestExplorePage(before: Long): ExplorePage? =
        explorePages.filter { it.day <= before }.maxByOrNull { it.day }

    /**
     * One mix's tracks, as resolved on the day they were asked for — the
     * answer a spec gave today, and the one it gives for the rest of the day:
     * the cast is drawn once (see [MixRotation]) and the page and the play
     * button must agree on it. Stored as library rows, so both map them
     * locally with no network at all.
     */
    @Serializable
    data class MixAnswer(
        val spec: String,
        val day: Long,
        val songs: List<SubsonicSong> = emptyList(),
        /** The ids of those of [songs] an AI brought forward. */
        val chosen: List<String> = emptyList(),
        /** Whether the listener had the AI on in the mixes; see [com.spacemusic.data.settings.AiPlace.MOODS]. */
        val ai: Boolean = true,
    )

    suspend fun storeMixAnswer(answer: MixAnswer) = withContext(Dispatchers.IO) {
        lock.withLock {
            mixAnswers = (listOf(answer) + mixAnswers.filterNot { it.spec == answer.spec })
                .filter { it.day >= answer.day - PAGE_DAYS_KEEP }
                .take(MIX_ANSWERS_KEEP)
            write(mixAnswersFile, encode(mixAnswers, MixAnswer.serializer()))
        }
    }

    fun mixAnswerOf(spec: String, day: Long): MixAnswer? =
        mixAnswers.firstOrNull { it.spec == spec && it.day == day }

    /** The last answer kept for [spec], whatever its day — for when nothing can answer it again. */
    fun latestMixAnswer(spec: String): MixAnswer? =
        latestMixAnswer { it == spec }

    /** The last answer kept for any spec [matching], for a mix whose spec turns with the day. */
    fun latestMixAnswer(matching: (String) -> Boolean): MixAnswer? =
        mixAnswers.filter { matching(it.spec) }.maxByOrNull { it.day }

    fun mixAnswersOf(day: Long): List<MixAnswer> = mixAnswers.filter { it.day == day }

    /** The casts mixes were opened with lately — what [MixRotation] keeps out of the next ones. */
    fun servedMixes(): List<MixRotation.Served> = mixHistory

    /** Notes a cast as heard, once a day per spec, forgetting the ones whose rest is over. */
    suspend fun noteServedMix(served: MixRotation.Served) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (mixHistory.any { it.spec == served.spec && it.day == served.day }) return@withLock
            mixHistory = (listOf(served) + mixHistory).filter { served.day - it.day < MixRotation.REST_DAYS }
            write(mixHistoryFile, encode(mixHistory, MixRotation.Served.serializer()))
        }
    }

    suspend fun markSynced(at: Long) = withContext(Dispatchers.IO) {
        lock.withLock {
            lastSyncAt = at
            write(File(folder, "last-sync"), at.toString())
        }
    }

    /** An album id as a file name — ids are base62 but the encoding is the server's to change. */
    private fun String.urlSafe() = replace(Regex("[^A-Za-z0-9_-]"), "_")

    // ── Reads ───────────────────────────────────────────────────────────

    fun hasData(): Boolean = loaded && albums.isNotEmpty()
    fun cachedAlbums(): List<SubsonicAlbum> = albums
    fun cachedArtists(): List<SubsonicArtist> = artists
    fun cachedGenres(): List<String> = genres
    fun cachedStarred(): List<SubsonicSong> = starred
    fun cachedStarredArtists(): List<SubsonicArtist> = starredArtists
    fun cachedStarredAlbums(): List<SubsonicAlbum> = starredAlbums
    fun cachedPlaylists(): List<SubsonicPlaylist> = playlists
    fun cachedSmartPlaylists(): List<SmartPlaylistRecord> = smartPlaylists

    /**
     * Whether the server ever said which of its playlists are smart — without
     * which any of them may be.
     */
    internal fun knowsSmartPlaylists(): Boolean = smartPlaylistsFile.isFile
    fun albumById(id: String): SubsonicAlbum? = albums.firstOrNull { it.id == id }
    fun artistById(id: String): SubsonicArtist? = artists.firstOrNull { it.id == id }
    fun albumsOfArtist(artistId: String): List<SubsonicAlbum> = albums.filter { it.artistId == artistId }
    fun songsOfAlbum(albumId: String): List<SubsonicSong> = songsByAlbum[albumId].orEmpty()
    fun songsOfPlaylist(playlistId: String): List<SubsonicSong> = songsByPlaylist[playlistId.urlSafe()].orEmpty()

    /** One track's row by the server's own id — the library the cache synced. */
    fun songById(id: String): SubsonicSong? = index().byId[id]

    /**
     * The cover id of the album behind a cover URL that could not be loaded:
     * [coverArt] is a track's own cover id, which servers mint per track.
     */
    fun albumCoverFor(coverArt: String): String? =
        index().albumOfCover[coverArt]?.let { albumById(it)?.coverArt }

    /** The cover id of the artist whose picture is at [url], if it is one of the library's. */
    fun artistCoverFor(url: String): String? =
        artists.firstOrNull { it.artistImageUrl == url }?.coverArt

    /**
     * The songs, arranged for the reads that look one up or search them all.
     * Built when first asked for after a change, so a sync storing album after
     * album pays nothing for it.
     */
    private class SongIndex(val version: Int, songs: List<SubsonicSong>) {
        val byId: Map<String, SubsonicSong> = songs.associateBy { it.id }
        val byGenre: Map<String, List<SubsonicSong>> by lazy {
            songs.filter { it.genre != null }.groupBy { it.genre!!.lowercase() }
        }
        val albumOfCover: Map<String, String> by lazy {
            songs.mapNotNull { row -> row.coverArt?.let { cover -> row.albumId?.let { cover to it } } }.toMap()
        }
        /** Each song with its title, and its whole searchable text, as [fold] writes them. */
        val searchable: List<Triple<SubsonicSong, String, String>> by lazy {
            songs.map { row ->
                val title = row.title.fold()
                Triple(row, title, "$title ${row.artist.orEmpty().fold()} ${row.album.orEmpty().fold()}")
            }
        }
    }

    private val songsVersion = AtomicInteger()
    @Volatile private var songIndex: SongIndex? = null

    /** Another number whenever the songs held have changed. */
    val songsRevision: Int get() = songsVersion.get()

    private fun songsMoved() { songsVersion.incrementAndGet() }

    private fun index(): SongIndex {
        val version = songsVersion.get()
        songIndex?.takeIf { it.version == version }?.let { return it }
        return SongIndex(version, cachedSongs()).also { songIndex = it }
    }

    /** Every track the cache holds — the songs list of each album it synced. */
    fun cachedSongs(): List<SubsonicSong> = songsByAlbum.values.flatten()

    /** The albums sorted as [type] would have them, where the cache can answer. */
    fun albumsAsListed(type: String, size: Int): List<SubsonicAlbum> {
        val byCreated = { a: SubsonicAlbum -> a.created.orEmpty() }
        val listed = when (type) {
            "newest" -> albums.sortedByDescending(byCreated)
            "recent" -> albums.sortedByDescending(byCreated)
            "frequent" -> albums.sortedByDescending(byCreated)
            "random" -> albums.shuffled()
            "alphabeticalByName" -> albums.sortedBy { it.name.lowercase() }
            else -> albums
        }
        return listed.take(size)
    }

    fun albumsByYear(from: Int, to: Int, size: Int): List<SubsonicAlbum> =
        albums.filter { (it.year ?: 0) in from..to }.take(size)

    fun songsByGenre(genre: String, count: Int): List<SubsonicSong> =
        index().byGenre[genre.lowercase()].orEmpty().shuffled().take(count)

    fun songCountOfGenre(genre: String): Int = index().byGenre[genre.lowercase()].orEmpty().size

    fun randomSongs(size: Int): List<SubsonicSong> = cachedSongs().shuffled().take(size)

    /**
     * Songs matching every word of [query], in the title, the artist or the
     * album — what the server's own search looks through — with the title's
     * matches first. Case and accents don't count: "coracao" finds "Coração".
     */
    fun searchSongs(query: String, limit: Int): List<SubsonicSong> {
        val asked = query.fold().trim()
        val words = asked.words()
        if (words.isEmpty()) return emptyList()
        return index().searchable
            .filter { (_, _, text) -> words.all { it in text } }
            .sortedBy { (_, title, _) ->
                when {
                    title.startsWith(asked) -> 0
                    asked in title -> 1
                    words.all { it in title } -> 2
                    else -> 3
                }
            }
            .take(limit)
            .map { it.first }
    }

    fun searchAlbums(query: String, limit: Int): List<SubsonicAlbum> =
        matching(albums, query) { "${it.name} ${it.artist}" }.take(limit)

    fun searchArtists(query: String, limit: Int): List<SubsonicArtist> =
        matching(artists, query) { it.name }.take(limit)

    fun playlistsByName(query: String): List<SubsonicPlaylist> =
        matching(playlists, query) { it.name }

    private fun <T> matching(rows: List<T>, query: String, text: (T) -> String): List<T> {
        val words = query.fold().words()
        if (words.isEmpty()) return emptyList()
        return rows.filter { row -> text(row).fold().let { folded -> words.all { it in folded } } }
    }

    private fun String.words(): List<String> = split(' ').filter { it.isNotBlank() }

    /** Lower case, without accents. */
    private fun String.fold(): String {
        val lower = lowercase(Locale.ROOT)
        if (lower.all { it.code < 0x80 }) return lower
        return Normalizer.normalize(lower, Normalizer.Form.NFD).replace(MARKS, "")
    }

    private val MARKS = Regex("\\p{M}+")
}
