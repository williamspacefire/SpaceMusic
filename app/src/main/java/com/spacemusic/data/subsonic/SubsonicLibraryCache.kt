package com.spacemusic.data.subsonic

import android.content.Context
import com.spacemusic.data.TrackLog
import com.spacemusic.data.model.KeyedMix
import com.spacemusic.data.model.MoodGenreSection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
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
    // The same lists as plain id sets, for the reads that only ask "is
    // this one starred?" — the media notification's favorite button asks on
    // every repaint, off the main thread, and must not scan.
    @Volatile private var starredIds: Set<String> = emptySet()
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
    @Volatile private var loaded = false
    @Volatile private var songsLoaded = false

    private val albumsFile get() = File(folder, "albums.json")
    private val artistsFile get() = File(folder, "artists.json")
    private val starredFile get() = File(folder, "starred.json")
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
    private val songsFolder get() = File(folder, "songs")

    /** When the cache was last filled, in epoch millis — 0 for never. */
    @Volatile var lastSyncAt: Long = 0L
        private set

    fun init(context: Context) {
        folder = File(context.filesDir, "subsonic-library").apply { mkdirs() }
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
            runCatching {
                if (artistsFile.exists()) {
                    artists = json.decodeFromString(ListSerializer(SubsonicArtist.serializer()), artistsFile.readText())
                }
                if (albumsFile.exists()) {
                    albums = json.decodeFromString(ListSerializer(SubsonicAlbum.serializer()), albumsFile.readText())
                }
                if (starredFile.exists()) {
                    starred = json.decodeFromString(ListSerializer(SubsonicSong.serializer()), starredFile.readText())
                    starredIds = starred.map { it.id }.toSet()
                    starredChanged.value += 1
                }
                if (starredArtistsFile.exists()) {
                    starredArtists = json.decodeFromString(ListSerializer(SubsonicArtist.serializer()), starredArtistsFile.readText())
                    starredArtistIds = starredArtists.map { it.id }.toSet()
                    starredArtistsChanged.value += 1
                }
                if (starredAlbumsFile.exists()) {
                    starredAlbums = json.decodeFromString(ListSerializer(SubsonicAlbum.serializer()), starredAlbumsFile.readText())
                    starredAlbumIds = starredAlbums.map { it.id }.toSet()
                    starredChanged.value += 1
                }
                if (playlistsFile.exists()) {
                    playlists = json.decodeFromString(ListSerializer(SubsonicPlaylist.serializer()), playlistsFile.readText())
                }
                if (genresFile.exists()) {
                    genres = json.decodeFromString(ListSerializer(String.serializer()), genresFile.readText())
                }
                if (topPicksFile.exists()) {
                    topPicks = json.decodeFromString(ListSerializer(TopPick.serializer()), topPicksFile.readText())
                }
                if (ytArtistsFile.exists()) {
                    val rows = json.decodeFromString(
                        ListSerializer(YtArtistMeta.serializer()), ytArtistsFile.readText(),
                    )
                    rows.forEach { ytArtists[it.artistId] = it }
                }
                if (aiPlaylistsFile.exists()) {
                    aiPlaylists = json.decodeFromString(ListSerializer(AiPlaylist.serializer()), aiPlaylistsFile.readText())
                }
                if (generatedPlaylistsFile.exists()) {
                    generatedPlaylists = json.decodeFromString(
                        ListSerializer(GeneratedPlaylist.serializer()), generatedPlaylistsFile.readText(),
                    )
                }
                if (mixesPageFile.exists()) {
                    mixesPages = json.decodeFromString(ListSerializer(MixesPage.serializer()), mixesPageFile.readText())
                }
                if (explorePageFile.exists()) {
                    explorePages = json.decodeFromString(ListSerializer(ExplorePage.serializer()), explorePageFile.readText())
                }
                if (mixAnswersFile.exists()) {
                    mixAnswers = json.decodeFromString(ListSerializer(MixAnswer.serializer()), mixAnswersFile.readText())
                }
                if (smartPlaylistsFile.exists()) {
                    smartPlaylists = json.decodeFromString(
                        ListSerializer(SmartPlaylistRecord.serializer()),
                        smartPlaylistsFile.readText(),
                    )
                }
                File(folder, "playlists-songs").listFiles().orEmpty().forEach { file ->
                    runCatching {
                        songsByPlaylist[file.nameWithoutExtension] =
                            json.decodeFromString(ListSerializer(SubsonicSong.serializer()), file.readText())
                    }.onFailure { TrackLog.w(TAG, "unreadable cached playlist ${file.name}") }
                }
                loaded = true
            }.onFailure { TrackLog.w(TAG, "library cache unreadable: ${it.message}") }
        }
    }

    /**
     * Reads the songs into memory, once, off the main thread.
     *
     * The consolidated snapshot ([writeSongsSnapshot], rewritten at the end
     * of every sync) is one read for the whole library; the per-album files
     * remain the fallback, for a snapshot an earlier build never wrote.
     */
    suspend fun ensureSongsLoaded() = withContext(Dispatchers.IO) {
        songsLock.withLock {
            if (songsLoaded || !::folder.isInitialized) return@withLock
            runCatching {
                val snapshot = File(folder, "songs.json")
                if (snapshot.exists()) {
                    json.decodeFromString(ListSerializer(SubsonicSong.serializer()), snapshot.readText())
                        .groupBy { it.albumId.orEmpty() }
                        .forEach { (albumId, rows) -> songsByAlbum[albumId] = rows }
                } else {
                    songsFolder.listFiles().orEmpty().forEach { file ->
                        runCatching {
                            val rows = json.decodeFromString(ListSerializer(SubsonicSong.serializer()), file.readText())
                            rows.firstOrNull()?.albumId?.let { songsByAlbum[it] = rows }
                        }.onFailure { TrackLog.w(TAG, "unreadable cache songs ${file.name}") }
                    }
                }
                songsLoaded = true
            }.onFailure { TrackLog.w(TAG, "library songs unreadable: ${it.message}") }
        }
    }

    /**
     * Writes every song the cache holds as one file, so the next launch reads
     * the library in a single parse instead of one per album. Called at the
     * end of a sync, when the per-album writes are done.
     */
    suspend fun writeSongsSnapshot() = withContext(Dispatchers.IO) {
        songsLock.withLock {
            write(File(folder, "songs.json"), encode(cachedSongs(), SubsonicSong.serializer()))
        }
    }

    private fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        file.writeText(text)
    }

    private inline fun <reified T> encode(list: List<T>, serializer: kotlinx.serialization.KSerializer<T>): String =
        json.encodeToString(ListSerializer(serializer), list)

    suspend fun storeArtists(rows: List<SubsonicArtist>) = withContext(Dispatchers.IO) {
        lock.withLock {
            artists = rows
            write(artistsFile, encode(rows, SubsonicArtist.serializer()))
        }
    }

    suspend fun storeAlbums(rows: List<SubsonicAlbum>) = withContext(Dispatchers.IO) {
        lock.withLock {
            albums = rows
            write(albumsFile, encode(rows, SubsonicAlbum.serializer()))
        }
    }

    /** Stores one album's tracks; the album's own row rides along if it changed. */
    suspend fun storeSongs(albumId: String, rows: List<SubsonicSong>) = withContext(Dispatchers.IO) {
        songsLock.withLock {
            songsByAlbum[albumId] = rows
            write(File(songsFolder, "${albumId.urlSafe()}.json"), encode(rows, SubsonicSong.serializer()))
        }
    }

    suspend fun storeStarred(rows: List<SubsonicSong>) = withContext(Dispatchers.IO) {
        lock.withLock {
            starred = rows
            starredIds = rows.map { it.id }.toSet()
            write(starredFile, encode(rows, SubsonicSong.serializer()))
            starredChanged.value += 1
        }
    }

    /** The server's starred artists — the Library page's Favorite artists shelf, offline too. */
    suspend fun storeStarredArtists(rows: List<SubsonicArtist>) = withContext(Dispatchers.IO) {
        lock.withLock {
            starredArtists = rows
            starredArtistIds = rows.map { it.id }.toSet()
            write(starredArtistsFile, encode(rows, SubsonicArtist.serializer()))
            starredArtistsChanged.value += 1
        }
    }

    /** The server's starred albums — the Library page's Favorite albums shelf, offline too. */
    suspend fun storeStarredAlbums(rows: List<SubsonicAlbum>) = withContext(Dispatchers.IO) {
        lock.withLock {
            starredAlbums = rows
            starredAlbumIds = rows.map { it.id }.toSet()
            write(starredAlbumsFile, encode(rows, SubsonicAlbum.serializer()))
            starredChanged.value += 1
        }
    }

    /**
     * Splices one starred album in or out in place, after a toggle the server
     * accepted — the artist-sized twin of [spliceStarredTrack]. [row] is the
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

    /**
     * Splices one starred track in or out in place, after a toggle the server
     * accepted — so the notification's read, the Library's Liked page and the
     * shelves agree immediately instead of waiting for the next sync to
     * converge them. [row] is the track's own row when star is adding it and
     * the cache holds one (a starred shelf needs a whole row); a null row on
     * star leaves the write to the next sync rather than store a stub.
     */
    suspend fun spliceStarredTrack(starredNow: Boolean, trackId: String, row: SubsonicSong?) = withContext(Dispatchers.IO) {
        lock.withLock {
            val next = if (starredNow) {
                val toAdd = row ?: return@withLock
                listOf(toAdd) + starred.filterNot { it.id == trackId }
            } else {
                starred.filterNot { it.id == trackId }
            }
            starred = next
            starredIds = next.map { it.id }.toSet()
            write(starredFile, encode(next, SubsonicSong.serializer()))
            starredChanged.value += 1
        }
    }

    /** The artist-sized twin of [spliceStarredTrack], same contract. */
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
    fun isTrackStarred(trackId: String): Boolean = trackId in starredIds

    /** Whether one of the cache's server's artists is starred, by its raw artist id. */
    fun isArtistStarred(artistId: String): Boolean = artistId in starredArtistIds

    /** Whether one of the cache's server's albums is starred, by its raw album id. */
    fun isAlbumStarred(albumId: String): Boolean = albumId in starredAlbumIds

    suspend fun storePlaylists(rows: List<SubsonicPlaylist>) = withContext(Dispatchers.IO) {
        lock.withLock {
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
            songsByPlaylist[playlistId] = rows
            write(File(folder, "playlists-songs/${playlistId.urlSafe()}.json"), encode(rows, SubsonicSong.serializer()))
        }
    }

    suspend fun storeGenres(values: List<String>) = withContext(Dispatchers.IO) {
        lock.withLock {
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
     * answer a spec gave today. CLAP and the genre windows are deterministic
     * within a day (the rotation seed *is* the day), so the stored answer is
     * the same cast the live read would return, minus the seconds of search
     * and per-track lookups. Stored as library rows, so the page maps them
     * locally with no network at all.
     */
    @Serializable
    data class MixAnswer(val spec: String, val day: Long, val songs: List<SubsonicSong> = emptyList())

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
    fun albumById(id: String): SubsonicAlbum? = albums.firstOrNull { it.id == id }
    fun artistById(id: String): SubsonicArtist? = artists.firstOrNull { it.id == id }
    fun albumsOfArtist(artistId: String): List<SubsonicAlbum> = albums.filter { it.artistId == artistId }
    fun songsOfAlbum(albumId: String): List<SubsonicSong> = songsByAlbum[albumId].orEmpty()
    fun songsOfPlaylist(playlistId: String): List<SubsonicSong> = songsByPlaylist[playlistId].orEmpty()

    /** One track's row by the server's own id — the library the cache synced. */
    fun songById(id: String): SubsonicSong? {
        for (rows in songsByAlbum.values) {
            for (row in rows) if (row.id == id) return row
        }
        return null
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
        cachedSongs().filter { it.genre.equals(genre, ignoreCase = true) }.shuffled().take(count)

    fun randomSongs(size: Int): List<SubsonicSong> = cachedSongs().shuffled().take(size)

    fun searchSongs(query: String, limit: Int): List<SubsonicSong> =
        cachedSongs().filter { it.title.contains(query, ignoreCase = true) }.take(limit)

    fun searchAlbums(query: String, limit: Int): List<SubsonicAlbum> =
        albums.filter { it.name.contains(query, ignoreCase = true) }.take(limit)

    fun searchArtists(query: String, limit: Int): List<SubsonicArtist> =
        artists.filter { it.name.contains(query, ignoreCase = true) }.take(limit)

    fun playlistsByName(query: String): List<SubsonicPlaylist> =
        playlists.filter { it.name.contains(query, ignoreCase = true) }
}
