package com.spacemusic.data.subsonic

import com.spacemusic.data.audiomuse.AudioMuseClient
import com.spacemusic.data.TrackLog
import com.spacemusic.data.audiomuse.AudioMuseTrack
import com.spacemusic.data.sources.TrackMatcher
import com.spacemusic.data.model.SearchFilter
import com.spacemusic.data.model.ArtistPage
import com.spacemusic.data.YtMusicRepository
import com.spacemusic.data.model.BrowseItem
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicGenre
import com.spacemusic.data.subsonic.SubsonicPlaylist
import com.spacemusic.data.smartplaylist.SmartPlaylists
import com.spacemusic.data.subsonic.SubsonicSong
import com.spacemusic.data.model.BrowseType
import com.spacemusic.data.model.DetailPage
import com.spacemusic.data.model.UserPlaylist
import com.spacemusic.data.model.HomeFeed
import com.spacemusic.data.model.HomeShelf
import com.spacemusic.data.model.TopPickMood
import com.spacemusic.data.model.TopPickKind
import com.spacemusic.data.model.TopPick
import com.spacemusic.data.model.KeyedMix
import com.spacemusic.data.model.AlbumFacts
import com.spacemusic.data.model.LibraryPage
import com.spacemusic.data.model.MoodGenre
import com.spacemusic.data.model.MoodGenreSection
import com.spacemusic.data.model.SearchResult
import com.spacemusic.data.model.ShelfItem
import com.spacemusic.data.model.ShelfKind
import com.spacemusic.data.model.ShelfLayout
import com.spacemusic.data.model.Song
import com.spacemusic.data.model.UiState
import com.spacemusic.data.settings.AiPlace
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.sources.SourceKind
import com.spacemusic.data.ai.CloudTaste
import com.spacemusic.data.albums.AlbumFactsReader
import com.spacemusic.data.ai.SongReader
import com.spacemusic.data.sources.SourceRegistry
import com.spacemusic.data.sources.SubsonicSource
import com.spacemusic.playback.TranscodeOffset
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.time.Instant
import java.time.LocalTime
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * The browsable side of the user's Subsonic library: home shelves, artist and
 * album pages, playlists, genres, search, and the recommendations AudioMuse
 * layers over the same library — everything the app's YouTube surfaces have
 * an equivalent of, drawn from the user's own server instead.
 *
 * [SubsonicSource] plays tracks and answers the substitution walk; this
 * repository is what the *screens* read — the library is the catalogue the
 * app browses. Both share one client per configured server.
 *
 * The app's own shapes are kept deliberately: a Subsonic album becomes the
 * same [DetailPage] an album page already renders, a playlist the same page a
 * playlist already renders, so the screens that consume them change not at
 * all — only where the rows come from.
 *
 * AudioMuse-AI, when configured, is preferred for every recommendation this
 * repository offers (radio seeds, text search, chat playlists, moods),
 * because it analysed *this* library: its answers name tracks the server
 * actually holds, by the server's own ids. When it isn't configured, the
 * Subsonic server's own similarity and the library's genres answer alone,
 * and nothing here fails — the features that need AudioMuse simply don't
 * appear.
 */
private const val TAG = "SpaceMusic"

object SubsonicRepository {

    /**
     * Whether the server answered its last ask. The screens read this to
     * grey a library track they cannot serve offline. Set by [SubsonicReach]
     * from the requests themselves, never by the pages: a page can fail with
     * the server fine, or fill itself from the cache without it.
     */
    val serverOnline = kotlinx.coroutines.flow.MutableStateFlow(true)

    /**
     * The source the browsable screens read, when the catalogue mode points
     * here: the first enabled Subsonic source, in stored order.
     *
     * Null when none is ready — every reader treats that as "no library
     * today" and falls back to YouTube's own surfaces, which is the mode's
     * promise rather than a failure.
     */
    fun activeSource(): SubsonicSource? =
        SourceRegistry.active().filterIsInstance<SubsonicSource>().firstOrNull()

    /** What the library knows of an album as a release. Null for a page that is not one of its albums. */
    suspend fun albumFacts(browseId: String): AlbumFacts? {
        if (!browseId.startsWith(ALBUM_PREFIX)) return null
        val subsonic = client() ?: return null
        SubsonicLibraryCache.ensureSongsLoaded()
        val album = SubsonicLibraryCache.albumById(browseId.removePrefix(ALBUM_PREFIX)) ?: return null
        return AlbumFactsReader.of(album, SubsonicLibraryCache.songsOfAlbum(album.id), subsonic, serverKey(subsonic))
    }

    /** The client of the active source, when there is one. */
    suspend fun client(): SubsonicClient? = activeSource()?.client()

    /**
     * The AudioMuse client of the configured recommendation server, or null
     * when none is configured. Its answers are trusted to name this
     * library's tracks because the server it analyses is the same one the
     * app plays from — the one configuration step is pointing both at the
     * same library.
     */
    fun audiomuse(readTimeoutSec: Long = 60): AudioMuseClient? {
        val url = AppSettings.audiomuseUrl.value
        if (url.isBlank()) return null
        val key = AppSettings.audiomuseApiKey.value
        return AudioMuseClient(
            baseUrl = url,
            authHeader = key.takeIf { it.isNotBlank() }?.let { "Bearer $it" },
            readTimeoutSec = readTimeoutSec,
        )
    }

    // ── Home ─────────────────────────────────────────────────────────────

    /**
     * The home feed of the user's own library, as the app's own shelves.
     *
     * Everything here is the server's own accounting — what was played
     * lately and most, what was starred, what each genre holds — so the page
     * is one round of parallel reads and lands at once. What AudioMuse can
     * add on top arrives separately in [homeWithAudiomuse], and is slotted in
     * under the first shelf when it does.
     *
     * Shape-compatible with [com.spacemusic.data.YtMusicRepository.home]
     * so the home screen consumes either without branching.
     */
    suspend fun home(turn: Long = 0): Result<HomeFeed> = withContext(Dispatchers.Default) { homeRemote(turn) }

    /**
     * The home feed as the cache can build it — the server's own shelves from
     * what was last synced. What needs a live service (AudioMuse's mixes, the
     * moods) is absent, and "Recently played"/"Most played" read as newest
     * since the cache holds no play accounting. Null when nothing is synced.
     */
    suspend fun homeFromCache(turn: Long = 0): HomeFeed? = withContext(Dispatchers.Default) { homeFromLibrary(turn) }

    private suspend fun homeFromLibrary(turn: Long): HomeFeed? {
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        if (!SubsonicLibraryCache.hasData()) return null
        val subsonic = client() ?: return null
        val key = serverKey(subsonic)
        val newest = SubsonicLibraryCache.albumsAsListed("newest", ADDED_AMONG)
        val genres = SubsonicLibraryCache.cachedGenres().map { name ->
            SubsonicGenre(value = name, songCount = SubsonicLibraryCache.songCountOfGenre(name))
        }
        val shelves = buildList {
            recents(subsonic, key)?.let(::add)
            addAll(automaticShelves(subsonic, key))
            addAll(suggestedShelves(subsonic, key))
            addAll(tasteShelves(subsonic, key, turn))
            playlistShelf(subsonic, SubsonicLibraryCache.cachedPlaylists())?.let(::add)
            addedShelf(newest, subsonic, key)?.let(::add)
            genreShelf(subsonic, genres)?.let(::add)
            albumShelf(
                "Rediscover your library", SubsonicLibraryCache.albumsAsListed("random", 10), subsonic, ShelfKind.REDISCOVER,
            )?.let(::add)
        }
        return HomeFeed(shelves = shelves, continuation = null)
    }

    /**
     * The shelves the listening itself fills, off the synced library and the
     * server's plays: nobody is asked, so they are the same with the server
     * away. [turn] deals another hand of the same taste, and the time of the
     * day and of the week leans it towards what is played then; see [Habits].
     */
    private suspend fun tasteShelves(subsonic: SubsonicClient, key: String, turn: Long): List<HomeShelf> =
        withContext(Dispatchers.Default) {
            SubsonicLibraryCache.ensureSongsLoaded()
            val now = System.currentTimeMillis()
            val library = SubsonicLibraryCache.cachedSongs()
            val byId = library.associateBy { it.id }
            val heard = Suggestions.heardOf(library)
            val random = Random(turn * 1_000_003 + LocalDate.now().toEpochDay())
            val habits = AutoPlaylists.habits(library, key, now)
            val leaning = habits.around(now)
            val leans = heard.associate { track ->
                val genre = byId[track.id]?.let(AutoPlaylists::genreOf)
                track.id to leaning.of(track.id, track.artistId, genre) *
                    habits.patience(track.id, track.count) * habits.fondness(track.id, track.artistId, genre)
            }
            val weights = heard.associate { it.id to Taste.weight(it, now) * leans.getValue(it.id) }
            // An artist here is one the library can open, compilations' "Various" aside.
            val artists = Taste.artists(heard, now) { leans.getValue(it.id) }
                .mapNotNull(SubsonicLibraryCache::artistById)
                .filter { isAnArtist(it.name) }
            val rankOf = artists.withIndex().associate { (rank, artist) -> artist.id to rank }
            fun albumCard(album: SubsonicAlbum) = ShelfItem(
                title = album.name,
                subtitle = album.artist,
                thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it) },
                videoId = null,
                browseId = albumBrowseId(album.id),
            )
            fun songs(rows: List<SubsonicSong>) = rows.map { SubsonicSongs.songOf(it, key, subsonic) }

            buildList {
                // The artists they are into now, not always the same three.
                val leading = Taste.draw(artists.take(MORE_FROM_AMONG), MORE_FROM_EASE, random)
                    .map { it to SubsonicLibraryCache.albumsOfArtist(it.id) }
                    .filter { (_, albums) -> albums.size >= MORE_FROM_LEAST }
                    .take(MORE_FROM_SHELVES)
                leading.forEach { (artist, albums) ->
                    add(
                        HomeShelf(
                            title = artist.name,
                            items = albums.shuffled(random).take(SHELF_ALBUMS).map(::albumCard),
                            kind = ShelfKind.MORE_FROM,
                            moreBrowseId = artistBrowseId(artist.id),
                            imageUrl = pictureOf(artist, subsonic),
                        ),
                    )
                }

                val lately = SubsonicRecents.ids(key).mapNotNullTo(HashSet()) { SubsonicSongs.parsePackedId(it)?.second }
                val favourites = heard.filterNot { it.id in lately }.sortedByDescending { weights.getValue(it.id) }
                val picks = Taste.capped(Taste.draw(favourites.take(QUICK_PICK_AMONG), QUICK_PICK_EASE, random), 2) { it.artistId }
                    .take(QUICK_PICK_ROWS)
                    .mapNotNull { byId[it.id] }
                songShelf("Quick picks", songs(picks), ShelfLayout.LIST, ShelfKind.QUICK_PICKS)?.let(::add)

                // Stations are for the artists the shelves above left out.
                val featured = leading.mapTo(HashSet()) { it.first.id }
                val stations = Taste.draw(artists.filterNot { it.id in featured }.take(STATIONS_AMONG), MORE_FROM_EASE, random)
                    .take(STATION_CARDS)
                    .map { artist ->
                        ShelfItem(
                            title = artist.name,
                            subtitle = "",
                            thumbnailUrl = pictureOf(artist, subsonic),
                            videoId = null,
                            browseId = SubsonicSongs.mixBrowseId("${artist.name} & Similar", "artist:${artist.id}:${artist.name}"),
                        )
                    }
                if (stations.size >= SHELF_LEAST) {
                    add(HomeShelf(title = "Stations for you", items = stations, kind = ShelfKind.STATIONS))
                }

                // Played much once and not in a long while.
                val away = heard
                    .filter { it.count >= FORGOTTEN_PLAYS && it.at > 0L && now - it.at > FORGOTTEN_DAYS * Taste.DAY_MS }
                    .sortedByDescending { it.count }
                val forgotten = Taste.capped(Taste.draw(away.take(FORGOTTEN_AMONG), FORGOTTEN_EASE, random), 2) { it.artistId }
                    .take(QUICK_PICK_ROWS)
                    .mapNotNull { byId[it.id] }
                if (forgotten.size >= SHELF_LEAST) {
                    songShelf("Forgotten favorites", songs(forgotten), ShelfLayout.LIST, ShelfKind.FORGOTTEN_FAVORITES)?.let(::add)
                }

                // The genres they listen to rather than the ones they own most
                // of, each led by the artists in it they already care for.
                val genres = heard
                    .mapNotNull { track -> byId[track.id]?.genre?.trim()?.takeIf { it.isNotEmpty() }?.let { it to weights.getValue(track.id) } }
                    .groupBy({ it.first }, { it.second })
                    .entries.sortedByDescending { it.value.sum() }
                    .map { it.key }
                val ofGenre = library.groupBy { it.genre?.trim() }
                Taste.draw(genres.take(GENRE_SHELVES_AMONG), GENRE_SHELVES_EASE, random)
                    .mapNotNull { genre ->
                        val albums = ofGenre[genre].orEmpty()
                            .mapNotNull { it.albumId }.distinct()
                            .mapNotNull(SubsonicLibraryCache::albumById)
                            .sortedBy { rankOf[it.artistId] ?: Int.MAX_VALUE }
                        val cards = Taste.capped(Taste.draw(albums, GENRE_ALBUM_EASE, random), 2) { it.artistId }.take(SHELF_ALBUMS)
                        if (cards.size < SHELF_LEAST) return@mapNotNull null
                        HomeShelf(
                            title = genre,
                            items = cards.map(::albumCard),
                            kind = ShelfKind.GENRE,
                            moreBrowseId = genreBrowseId(genre),
                        )
                    }
                    .take(GENRE_SHELVES)
                    .let(::addAll)

                val yours = artists.take(ARTIST_CARDS).map { artist ->
                    ShelfItem(
                        title = artist.name,
                        subtitle = "Artist",
                        thumbnailUrl = pictureOf(artist, subsonic),
                        videoId = null,
                        browseId = artistBrowseId(artist.id),
                    )
                }
                if (yours.isNotEmpty()) add(HomeShelf(title = "Your artists", items = yours, kind = ShelfKind.ARTISTS))
            }
        }

    /** An artist's own picture, or a cover of theirs. */
    private fun pictureOf(artist: SubsonicArtist, subsonic: SubsonicClient): String? =
        artist.artistImageUrl?.takeIf { it.isNotBlank() }
            ?: artist.coverArt?.let { subsonic.coverArtUrl(it) }
            ?: SubsonicLibraryCache.albumsOfArtist(artist.id).firstNotNullOfOrNull { it.coverArt }?.let { subsonic.coverArtUrl(it) }

    /**
     * What [Suggestions] last worked out, as shelves, with the day's AI
     * playlists beside its mixes. Read off this device alone.
     */
    private suspend fun suggestedShelves(subsonic: SubsonicClient, key: String): List<HomeShelf> {
        SubsonicLibraryCache.ensureSongsLoaded()
        val set = Suggestions.latest(key).takeIf { audiomuse() != null }
        fun songs(ids: List<String>) = ids.mapNotNull(SubsonicLibraryCache::songById)
            .map { row -> SubsonicSongs.songOf(row, key, subsonic) }
        return buildList {
            set?.because.orEmpty().forEach { because ->
                val seed = SubsonicLibraryCache.songById(because.seed) ?: return@forEach
                songShelf(seed.title, songs(because.ids).markedIn(because.chosen), ShelfLayout.LIST, ShelfKind.BECAUSE_YOU_PLAYED)
                    ?.copy(imageUrl = SubsonicSongs.songOf(seed, key, subsonic).thumbnailUrl)
                    ?.let(::add)
            }
            val covers = HashSet<String?>()
            val mixes = set?.mixes.orEmpty().map { mix ->
                val rows = songs(mix.ids)
                ShelfItem(
                    title = "Mix ${mix.index + 1}",
                    subtitle = mix.artists.joinToString(", "),
                    // Two mixes leading with one album would look like one mix.
                    thumbnailUrl = (rows.firstOrNull { covers.add(it.thumbnailUrl) } ?: rows.firstOrNull())?.thumbnailUrl,
                    videoId = null,
                    browseId = SubsonicSongs.mixBrowseId("Mix ${mix.index + 1}", "daily:${set?.day}:${mix.index}"),
                )
            }
            val made = mixes + aiMixes().map { it.item }
            if (made.isNotEmpty()) add(HomeShelf(title = "Made for you", items = made, kind = ShelfKind.MADE_FOR_YOU))
            songShelf("New to you", songs(set?.unheard.orEmpty()).take(NEW_ROWS).markedIn(set?.chosen), ShelfLayout.LIST, ShelfKind.NEW_TO_YOU)
                ?.let(::add)
        }
    }

    /** What the connected library's rows are kept under, or null when there is none. */
    suspend fun libraryKey(): String? = client()?.let { serverKey(it) }

    /** What the listener sees each of [AutoPlaylists] called; the app says it in their language. */
    @Volatile var nameOfAuto: (AutoPlaylists.Made) -> String = { made -> made.kind.name.lowercase().replace('_', ' ') }

    /** The playlists that make themselves, as shelves: the moment's laid out, the others as cards. */
    private suspend fun automaticShelves(subsonic: SubsonicClient, key: String): List<HomeShelf> {
        SubsonicLibraryCache.ensureSongsLoaded()
        val made = runCatching { AutoPlaylists.current(key, SubsonicLibraryCache.cachedSongs()) }
            .onFailure { TrackLog.w(TAG, "automatic playlists failed: ${it.message}") }
            .getOrDefault(emptyList())
        val covers = HashSet<String?>()
        val songs = made.associateWith { playlist ->
            playlist.ids.mapNotNull(SubsonicLibraryCache::songById).map { row -> SubsonicSongs.songOf(row, key, subsonic) }
        }
        val (now, others) = made.partition { it.kind == AutoPlaylists.Kind.MOMENT }
        return buildList {
            now.firstOrNull()?.let { playlist ->
                val name = nameOfAuto(playlist)
                songShelf(name, songs.getValue(playlist).take(MOMENT_ROWS).markedIn(playlist.chosen), ShelfLayout.LIST, ShelfKind.MOMENT)
                    ?.copy(moreBrowseId = SubsonicSongs.mixBrowseId(name, playlist.spec))
                    ?.let(::add)
            }
            val cards = others.mapNotNull { playlist ->
                val rows = songs.getValue(playlist).ifEmpty { return@mapNotNull null }
                val name = nameOfAuto(playlist)
                ShelfItem(
                    title = name,
                    subtitle = rows.map { it.artist }.filter { it.isNotBlank() }.distinct().take(AUTO_BILLED).joinToString(", "),
                    // Two of them often lead with the same track.
                    thumbnailUrl = (rows.firstOrNull { covers.add(it.thumbnailUrl) } ?: rows.first()).thumbnailUrl,
                    videoId = null,
                    browseId = SubsonicSongs.mixBrowseId(name, playlist.spec),
                )
            }
            if (cards.isNotEmpty()) add(HomeShelf(title = "From your listening", items = cards, kind = ShelfKind.AUTO_PLAYLISTS))
        }
    }

    private suspend fun homeRemote(turn: Long): Result<HomeFeed> = runCatching {
        val subsonic = client()
            ?: return@runCatching HomeFeed(shelves = emptyList(), continuation = null)
        val key = serverKey(subsonic)
        coroutineScope {
            suspend fun albums(type: String, size: Int): List<SubsonicAlbum> =
                runCatching { subsonic.albums(type = type, size = size) }.getOrDefault(emptyList())

            // This one is allowed to fail, and the page with it: with every
            // read answering a failure as "nothing", an unreachable server
            // built an empty home and put it over the cache's full one.
            val newest = async { subsonic.albums(type = "newest", size = ADDED_AMONG) }
            val frequent = async { albums("frequent", 14) }
            val random = async { albums("random", 10) }
            val playlists = async { listedPlaylists(subsonic) }
            val genres = async { runCatching { subsonic.genres() }.getOrDefault(emptyList()) }
            val plays = async { refreshServerPlays() }
            awaitAll(newest, frequent, random, playlists, genres, plays)

            val shelves = buildList {
                recents(subsonic, key)?.let(::add)
                addAll(automaticShelves(subsonic, key))
                addAll(suggestedShelves(subsonic, key))
                addAll(tasteShelves(subsonic, key, turn))
                playlistShelf(subsonic, playlists.await())?.let(::add)
                albumShelf("Most played", frequent.await(), subsonic, ShelfKind.MOST_PLAYED)?.let(::add)
                genreShelf(subsonic, genres.await())?.let(::add)
                addedShelf(newest.await(), subsonic, key)?.let(::add)
                albumShelf("Rediscover your library", random.await(), subsonic, ShelfKind.REDISCOVER)?.let(::add)
            }
            TrackLog.d(TAG, "library home: " + shelves.joinToString { "${it.title}=${it.items.size}" })
            HomeFeed(shelves = shelves, continuation = null)
        }
    }

    /** Whether a two-day generation is walking right now. */
    @Volatile private var aiGenerating = false
    private val aiScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /**
     * The shelves AudioMuse adds to the home feed, brought up to date: worked
     * out again when they have grown old or [renew] asks — see [Suggestions].
     * It takes seconds, which is why [home] and [homeFromCache] already carry
     * the last ones, and these replace them in place.
     *
     * The two-day generation of the AI playlists runs beside this call, not
     * in it: the pipeline takes minutes per playlist. What is stored shows
     * now; what the walk lands shows on the next refresh.
     */
    suspend fun homeWithAudiomuse(renew: Boolean = false): List<HomeShelf> =
        withContext(Dispatchers.Default) { audiomuseShelves(renew) }

    private suspend fun audiomuseShelves(renew: Boolean): List<HomeShelf> {
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        // Asked once; a walk already running is left to finish.
        if (!aiGenerating) {
            aiGenerating = true
            aiScope.launch {
                runCatching { ensureAiPlaylists(subsonic, key) }
                    .onFailure { TrackLog.w(TAG, "AI playlist generation failed: ${it.message}") }
                aiGenerating = false
            }
        }
        return runCatching {
            SubsonicLibraryCache.ensureSongsLoaded()
            audiomuse(readTimeoutSec = MIX_TIMEOUT_SEC)?.let { muse ->
                Suggestions.current(
                    muse = muse,
                    server = key,
                    library = SubsonicLibraryCache.cachedSongs(),
                    recent = SubsonicRecents.ids(key).mapNotNull { SubsonicSongs.parsePackedId(it)?.second },
                    renew = renew,
                )
                // What the moment's own tracks lead to, for the playlists drawn next.
                val asking = AutoPlaylists.current(key, SubsonicLibraryCache.cachedSongs()).filterNot { it.widened }.flatMap { it.seeds }
                if (asking.isNotEmpty()) Suggestions.learnAround(muse, asking)
            }
            // Neither is put to work with nowhere left to have a say.
            if ((AiPlace.entries - AiPlace.WRITTEN).any(AppSettings::aiIn)) {
                SongReader.onLibrary()
                CloudTaste.onLibrary(key, SubsonicLibraryCache.cachedSongs())
            }
            suggestedShelves(subsonic, key) + automaticShelves(subsonic, key)
        }.onFailure { TrackLog.w(TAG, "suggestions failed: ${it.message}") }.getOrDefault(emptyList())
    }

    /**
     * The day's AI-made playlists: stored once and read back for the rest of
     * the day, generated — titles invented by AudioMuse's LLM, then a
     * playlist gathered per title — when the day is new.
     */
    private suspend fun aiMixes(): List<KeyedMix> {
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        val day = LocalDate.now().toEpochDay()
        // Today's, or the last day that made it — the shelf never blanks
        // because a generation failed; the fresh one lands when it lands.
        val lists = SubsonicLibraryCache.aiPlaylistsOf(day)
            .ifEmpty { SubsonicLibraryCache.latestAiPlaylists(day + 1).orEmpty() }
            .filter { it.local || AppSettings.aiIn(AiPlace.WRITTEN) }
        return lists.map { playlist ->
            KeyedMix(
                ShelfItem(
                    title = playlist.title,
                    subtitle = if (playlist.local) "${playlist.songs.size} songs" else "AudioMuse · ${playlist.songs.size} songs",
                    thumbnailUrl = playlist.songs.firstOrNull()?.coverArt?.let { subsonic.coverArtUrl(it) },
                    videoId = null,
                    browseId = SubsonicSongs.mixBrowseId(playlist.title, "ai:${playlist.day}:${playlist.index}"),
                ),
                playlist.title,
            )
        }
    }

    /**
     * The day's generation. With AudioMuse: its own LLM invents the day's
     * playlist names, then gathers a playlist per name; the results are
     * stored whole, so the day pays the generation once and every open after
     * reads the cache. Names the model answers in any other shape are
     * dropped, and a name whose gathering came up empty is left out.
     *
     * Without AudioMuse the same names are filled from the server's own
     * accounting — see [localAiPlaylists]. Not sonic analysis, but the
     * listener's library answering for itself.
     */
    private suspend fun generateAiPlaylists(day: Long, subsonic: SubsonicClient, key: String): List<SubsonicLibraryCache.AiPlaylist> {
        val muse = audiomuse() ?: return localAiPlaylists(day, subsonic)
        // The day's names are drawn here, from a deck wide enough that a day
        // never repeats the last. AudioMuse's own agent — the pipeline that
        // grounds a title in the listener's library and orders the result —
        // is then asked for the tracks each name deserves.
        val scenes = AI_SCENES
        val flavors = AI_FLAVORS
        val names = (0 until AI_PLAYLISTS).map { i ->
            val scene = scenes[((day + i * 7) % scenes.size).toInt()]
            val flavor = flavors[((day + i * 3) % flavors.size).toInt()]
            ("$scene $flavor").replaceFirstChar { it.uppercase() }
        }
        var done = 0
        val semaphore = Semaphore(2)
        val playlists = coroutineScope {
            names.mapIndexed { index, title ->
                async {
                    semaphore.withPermit {
                        val gathered = runCatching {
                            muse.chatPlaylist(
                                "Make a playlist called \"$title\" for my library.",
                                n = AI_TRACKS,
                            ).queryResults
                        }.getOrDefault(emptyList())
                            .mapNotNull { track ->
                                runCatching { track.rowAsSong(subsonic, key) }.getOrNull()
                            }
                            .ifEmpty {
                                muse.searchByText(title, AI_TRACKS)
                                    .mapNotNull { track -> runCatching { track.rowAsSong(subsonic, key) }.getOrNull() }
                            }
                            .distinctBy { it.videoId }
                        done++
                        TrackLog.d(TAG, "ai playlist \"$title\": ${gathered.size} songs ($done/$names.size)")
                        SubsonicLibraryCache.AiPlaylist(
                            day = day,
                            index = index,
                            title = title,
                            songs = gathered.map { row ->
                                runCatching { subsonic.call("getSong.view", listOf("id" to row.videoId.substringAfterLast("::"))).song }
                                    .getOrNull() ?: runCatching {
                                    subsonic.search(row.title, songCount = 1).song.firstOrNull { it.title == row.title }
                                }.getOrNull()
                            }.filterNotNull(),
                        )
                    }
                }
            }.awaitAll().filter { it.songs.isNotEmpty() }
        }
        if (playlists.isNotEmpty()) SubsonicLibraryCache.storeAiPlaylists(day, playlists)
        return playlists
    }

    /**
     * The day's generation without AudioMuse: the same deck of names, filled
     * from the server's own accounting instead of sonic analysis — what this
     * account plays most, what it played lately (on this device or any other
     * signed in to the same server), what it starred, what it added lately,
     * a genre of the day, and a discovery pull. Each reads a pool wider than
     * the playlist shows and takes the day's window, so the six turn daily
     * the way the AudioMuse ones do. Stored exactly like them, so every
     * reader — the shelf, the cache feed, the mix page — is unchanged.
     */
    private suspend fun localAiPlaylists(day: Long, subsonic: SubsonicClient): List<SubsonicLibraryCache.AiPlaylist> {
        SubsonicLibraryCache.ensureSongsLoaded()
        val scenes = AI_SCENES
        val flavors = AI_FLAVORS
        val names = (0 until AI_PLAYLISTS).map { i ->
            val scene = scenes[((day + i * 7) % scenes.size).toInt()]
            val flavor = flavors[((day + i * 3) % flavors.size).toInt()]
            ("$scene $flavor").replaceFirstChar { it.uppercase() }
        }
        val genres = SubsonicLibraryCache.cachedGenres().filter { it.isNotBlank() }
        val playlists = coroutineScope {
            names.mapIndexed { index, title ->
                async {
                    val pool = localAiPool(index, day, subsonic, genres)
                    // The day's window over the pool — the rotation the CLAP
                    // mixes use: the same pool, a different quarter of it
                    // tomorrow, the pool's own ranking kept within the day.
                    val window = (pool.size - AI_TRACKS).coerceAtLeast(0)
                    val off = if (window == 0) 0 else ((day + index) % (window + 1)).toInt()
                    val songs = pool.drop(off).take(AI_TRACKS).distinctBy { it.id }
                    SubsonicLibraryCache.AiPlaylist(
                        day = day,
                        index = index,
                        title = title,
                        songs = songs,
                        local = true,
                    )
                }
            }.awaitAll().filter { it.songs.isNotEmpty() }
        }
        if (playlists.isNotEmpty()) SubsonicLibraryCache.storeAiPlaylists(day, playlists)
        TrackLog.d(TAG, "local ai playlists: ${playlists.sumOf { it.songs.size }} songs across ${playlists.size} lists")
        return playlists
    }

    /** The pool behind one of the local playlists — see [localAiPlaylists]. */
    private suspend fun localAiPool(index: Int, day: Long, subsonic: SubsonicClient, genres: List<String>): List<SubsonicSong> {
        val cached = SubsonicLibraryCache.cachedSongs()
        return when (index % AI_PLAYLISTS) {
            // Most played, the server's own count.
            0 -> cached.filter { (it.playCount ?: 0L) > 0 }.sortedByDescending { it.playCount ?: 0L }
            // Lately played — the same `played` timestamps the Recents shelf
            // reads, so plays made in other players land here too.
            1 -> cached.filter { it.played != null }
                .sortedByDescending { runCatching { Instant.parse(it.played) }.getOrNull() ?: Instant.EPOCH }
            // Starred, or whatever the cache holds when nothing is.
            2 -> SubsonicLibraryCache.cachedStarred().ifEmpty { cached.shuffled() }
            // Lately added: the newest albums' tracks, cache answering when
            // the server doesn't.
            3 -> {
                val albums = runCatching { subsonic.albums("newest", 24) }.getOrDefault(emptyList())
                    .ifEmpty { SubsonicLibraryCache.albumsAsListed("newest", 24) }
                coroutineScope {
                    albums.map { album ->
                        async { songsOfListedAlbum(subsonic, album.id) }
                    }.awaitAll().flatten()
                }.ifEmpty { cached.shuffled() }
            }
            // A genre of the day, read wide and windowed.
            4 -> {
                val genre = genres.getOrNull((day % genres.size).toInt()) ?: return cached.shuffled()
                runCatching { subsonic.songsByGenre(genre, 150) }.getOrDefault(emptyList())
                    .ifEmpty { SubsonicLibraryCache.songsByGenre(genre, 150) }
            }
            // Discovery: the server's random draw.
            else -> runCatching { subsonic.randomSongs(80) }.getOrDefault(emptyList())
                .ifEmpty { SubsonicLibraryCache.randomSongs(80) }
        }
    }

    /**
     * Makes sure the two days the shelf draws on — today's and tomorrow's —
     * are stored, generating whichever is missing. Called from the home
     * feed's background load: a launch after midnight fills the new day
     * while yesterday's keeps showing, and a day the AI could not answer
     * simply is retried on the next one.
     */
    private suspend fun ensureAiPlaylists(subsonic: SubsonicClient, key: String) {
        // Without AudioMuse they are the server's own counting, and no AI's.
        if (!AppSettings.aiIn(AiPlace.WRITTEN) && audiomuse() != null) return
        val today = LocalDate.now().toEpochDay()
        for (day in listOf(today, today + 1)) {
            if (SubsonicLibraryCache.aiPlaylistsOf(day).isNotEmpty()) continue
            val rows = generateAiPlaylists(day, subsonic, key)
            if (rows.isNotEmpty()) SubsonicLibraryCache.storeAiPlaylists(day, rows)
        }
    }

    // ── Server playlists, as the app's own playlist layer ─────────────────

    /**
     * The server's playlists, as the picker and the Library tab read them.
     * The page address rides in [UserPlaylist.browseIdOverride] so a tap
     * opens the server's playlist page; additions still speak the raw id.
     */
    suspend fun serverPlaylists(): List<UserPlaylist> {
        val subsonic = client() ?: return emptyList()
        return userPlaylists(listedPlaylists(subsonic), subsonic)
    }

    /** The cache's copy of the server's playlists, shaped the same way — the tab's first paint. */
    suspend fun serverPlaylistsCached(): List<UserPlaylist> {
        SubsonicLibraryCache.ensureLoaded()
        val subsonic = client() ?: return emptyList()
        return userPlaylists(SubsonicLibraryCache.cachedPlaylists(), subsonic)
    }

    private fun userPlaylists(rows: List<SubsonicPlaylist>, subsonic: SubsonicClient): List<UserPlaylist> =
        rows.map { playlist ->
            UserPlaylist(
                playlistId = playlist.id,
                title = playlist.name,
                subtitle = playlistSubtitle(playlist),
                thumbnailUrl = playlist.coverArt?.let { subsonic.coverArtUrl(it) },
                browseIdOverride = playlistBrowseId(playlist.id),
                smart = SmartPlaylists.isOnServer(playlist.id),
            )
        } + localUserPlaylists()

    /**
     * The smart playlists kept on this device, as the picker's list reads them
     * — after the server's, since to every menu that renames, deletes or
     * opens one they are the same kind of thing.
     */
    private fun localUserPlaylists(): List<UserPlaylist> =
        SmartPlaylists.local.value.map { playlist ->
            UserPlaylist(
                playlistId = playlist.id,
                title = playlist.name,
                subtitle = "Smart playlist",
                thumbnailUrl = null,
                browseIdOverride = playlist.browseId,
                smart = true,
            )
        }

    /** "7 songs", "1 song" — the count a playlist card and row are subtitled with. */
    private fun songsLabel(count: Int): String = "$count ${if (count == 1) "song" else "songs"}"

    /** The tracks of one of the server's playlists, as rows that play. */
    suspend fun serverPlaylistSongs(playlistId: String): List<Song> {
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        return runCatching { subsonic.playlist(playlistId)?.entry.orEmpty() }
            .getOrElse {
                SubsonicLibraryCache.ensureLoaded()
                SubsonicLibraryCache.songsOfPlaylist(playlistId)
            }
            .map { row -> SubsonicSongs.songOf(row, key, subsonic) }
    }

    /**
     * Adds library tracks to a server playlist. The queue carries the packed
     * playback key, the server wants its own track id — the same unpack
     * Recents' read-back needed applies here, and a row whose key isn't this
     * server's is skipped rather than added as nothing.
     */
    suspend fun serverPlaylistAdd(playlistId: String, songs: List<Song>): Int {
        val subsonic = client() ?: return 0
        val trackIds = songs.mapNotNull { SourceRegistry.parseTrackKey(it.videoId)?.second }
        if (trackIds.isEmpty()) return 0
        return runCatching {
            subsonic.updatePlaylistAdd(playlistId, trackIds)
            trackIds.size
        }.getOrDefault(0)
    }

    /** Whether one of the server's playlists already holds a track. */
    suspend fun serverPlaylistHas(playlistId: String, song: Song): Boolean {
        val trackId = SourceRegistry.parseTrackKey(song.videoId)?.second ?: return false
        return serverPlaylistSongs(playlistId).any { row ->
            SourceRegistry.parseTrackKey(row.videoId)?.second == trackId
        }
    }

    /**
     * Creates a server playlist, seeded with [song] when the flow began from
     * a track's menu. Answers the new playlist as the picker reads it, or
     * null when the server refused.
     */
    suspend fun serverPlaylistCreate(name: String, song: Song?): UserPlaylist? {
        val subsonic = client() ?: return null
        val seed = song?.let { SourceRegistry.parseTrackKey(it.videoId)?.second }
        val id = runCatching { subsonic.createPlaylist(name, listOfNotNull(seed)) }.getOrNull()
            ?: return null
        return UserPlaylist(
            playlistId = id,
            title = name,
            subtitle = if (seed == null) "0 songs" else "1 song",
            thumbnailUrl = null,
            browseIdOverride = playlistBrowseId(id),
        )
    }

    /** Renames one of the server's playlists. */
    suspend fun serverPlaylistRename(playlistId: String, name: String): Boolean {
        val subsonic = client() ?: return false
        return runCatching { subsonic.renamePlaylist(playlistId, name) }.isSuccess
    }

    /** Deletes one of the server's playlists, on the server. */
    suspend fun serverPlaylistDelete(playlistId: String): Boolean {
        val subsonic = client() ?: return false
        return runCatching { subsonic.deletePlaylist(playlistId) }.isSuccess
    }

    /**
     * Removes one row from a server playlist by its 0-based position, as
     * [serverPlaylistSongs] lists them. The API expresses a removal as a
     * position, not a track id, so the caller reads the position off the page
     * it is looking at.
     */
    suspend fun serverPlaylistRemoveAt(playlistId: String, position: Int): Boolean {
        val subsonic = client() ?: return false
        return runCatching { subsonic.updatePlaylistRemove(playlistId, listOf(position)) }.isSuccess
    }

    /**
     * "Recents": the tracks played most lately, one row per track — in this
     * app or any other on the account, in the order they were played. See
     * [SubsonicRecents] for the two records it is read from.
     */
    private suspend fun recents(subsonic: SubsonicClient, key: String): HomeShelf? =
        songShelf(RECENTS_TITLE, playedLately(subsonic, key, RECENT_ROWS), ShelfLayout.LIST, ShelfKind.RECENTS)

    /** The [count] tracks played last, each row as the library now has it. */
    private suspend fun playedLately(subsonic: SubsonicClient, key: String, count: Int): List<Song> = coroutineScope {
        SubsonicLibraryCache.ensureSongsLoaded()
        // A few to spare, for the ones the library no longer holds.
        SubsonicRecents.ids(key, count + count / 2)
            .map { id ->
                async {
                    // The list stores playback keys — `src:<config>::<track>`
                    // — and the server knows the track part only.
                    val trackId = SubsonicSongs.parsePackedId(id)?.second ?: return@async null
                    // The last sync's copy answers first: a list this long
                    // used to walk the server one getSong after another.
                    (SubsonicLibraryCache.songById(trackId)
                        ?: runCatching { subsonic.call("getSong.view", listOf("id" to trackId)).song }
                            .onFailure { TrackLog.d(TAG, "recents: $trackId not read back: ${it.message}") }
                            .getOrNull())
                        ?.let { row -> SubsonicSongs.songOf(row, key, subsonic) }
                }
            }
            .awaitAll()
            .filterNotNull()
            .take(count)
    }

    /**
     * The Recents shelf from what is already on this device — its own notes
     * and the server's plays as last asked — and the synced library: what a
     * play changes on Home, without asking for the page.
     */
    suspend fun recentsShelf(): HomeShelf? = withContext(Dispatchers.Default) {
        val subsonic = client() ?: return@withContext null
        runCatching { recents(subsonic, serverKey(subsonic)) }.getOrNull()
    }

    private val askingPlays = Mutex()

    /** When the server's plays were last asked for, and of which server. */
    @Volatile private var playsAsked: Pair<String, Long>? = null

    /**
     * Brings [ServerPlays] up to date: whatever was played since it was last
     * asked, in any app. One small read when little has — it is asked for at
     * every visit to Home — and the whole history the first time, which is
     * what the counts behind the suggestions and an artist's top songs want.
     *
     * Answers whether the order of the latest plays moved. Nothing is asked
     * again within [maxAgeMs], and a server that can't be asked changes nothing.
     */
    suspend fun refreshServerPlays(maxAgeMs: Long = 0L): Boolean = askingPlays.withLock {
        val subsonic = client() ?: return@withLock false
        val key = serverKey(subsonic)
        val now = System.currentTimeMillis()
        playsAsked?.let { (server, at) -> if (server == key && now - at < maxAgeMs) return@withLock false }
        val known = ServerPlays.latest(key).firstOrNull()?.at ?: 0L
        val plays = nativePlays(known) ?: runCatching { albumPlays(subsonic) }
            .onFailure { TrackLog.d(TAG, "plays not asked: ${it.message}") }
            .getOrNull()
            ?: return@withLock false
        playsAsked = key to now
        ServerPlays.store(key, plays).also { moved ->
            TrackLog.d(TAG, "server plays: ${plays.size} read in ${System.currentTimeMillis() - now} ms, order moved=$moved")
        }
    }

    /** The plays newer than [known], from Navidrome's own API; null where there is none to ask. */
    private suspend fun nativePlays(known: Long): List<ServerPlays.Play>? {
        val navidrome = SmartPlaylists.nativeClient() ?: return null
        return runCatching {
            val plays = mutableListOf<ServerPlays.Play>()
            val page = if (known > 0L) PLAYS_PAGE else PLAYS_FIRST_PAGE
            while (plays.size < PLAYS_MAX) {
                val rows = navidrome.played(plays.size, plays.size + page).mapNotNull { row ->
                    ServerPlays.millisOf(row.playDate)?.let { ServerPlays.Play(row.id, row.playCount ?: 1L, it) }
                }
                plays += rows
                if (rows.size < page || rows.last().at <= known) break
            }
            plays
        }.onFailure { TrackLog.d(TAG, "plays not listed natively: ${it.message}") }.getOrNull()
    }

    /**
     * The same from the Subsonic API alone, which dates a track's last play
     * but lists only albums by theirs: the latest few are walked.
     */
    private suspend fun albumPlays(subsonic: SubsonicClient): List<ServerPlays.Play> = coroutineScope {
        subsonic.albums(type = "recent", size = SERVER_RECENT_ALBUMS)
            .map { album -> async { runCatching { subsonic.album(album.id)?.song.orEmpty() }.getOrDefault(emptyList()) } }
            .awaitAll()
            .flatten()
            // No date, no play: putting an unplayed track up is how a
            // compilation's track one once headlined Recents.
            .mapNotNull { row ->
                ServerPlays.millisOf(row.played)?.let { ServerPlays.Play(row.id, row.playCount ?: 1L, it) }
            }
    }

    /** The listening record, newest first: the History page's whole list, and the car's Recents. */
    suspend fun listeningHistory(): Result<List<Song>> = withContext(Dispatchers.Default) {
        runCatching {
            val subsonic = client() ?: return@runCatching emptyList()
            refreshServerPlays(maxAgeMs = PLAYS_FRESH_MS)
            playedLately(subsonic, serverKey(subsonic), HISTORY_ROWS)
        }
    }

    private fun playlistShelf(subsonic: SubsonicClient, list: List<SubsonicPlaylist>): HomeShelf? {
        val items = list.map { playlist -> playlistCard(playlist, subsonic) }
        return HomeShelf(title = LibraryPage.PLAYLISTS_SHELF, items = items, kind = ShelfKind.PLAYLISTS)
            .takeIf { items.isNotEmpty() }
    }

    /**
     * The Library's Playlists shelf: the server's playlists, then the smart
     * ones this device keeps — the two read as one list, because to whoever
     * is browsing them they are.
     */
    private suspend fun libraryPlaylistShelf(subsonic: SubsonicClient, server: List<ShelfItem>): HomeShelf? {
        val items = server + localSmartCards(subsonic)
        return HomeShelf(title = LibraryPage.PLAYLISTS_SHELF, items = items).takeIf { items.isNotEmpty() }
    }

    /**
     * A server playlist as a card, wherever one is listed — the Library and
     * Home shelves, the artist page's Playlists row. One builder for them
     * all, so a card says the same thing wherever it is drawn, including
     * that a smart playlist is one: the card then wears the mark beside its
     * name, and no menu offers to add a track to it.
     */
    private fun playlistCard(playlist: SubsonicPlaylist, subsonic: SubsonicClient) = ShelfItem(
        title = playlist.name,
        subtitle = playlistSubtitle(playlist),
        thumbnailUrl = playlist.coverArt?.let { subsonic.coverArtUrl(it) },
        videoId = null,
        browseId = playlistBrowseId(playlist.id),
        isSmart = SmartPlaylists.isOnServer(playlist.id),
    )

    /**
     * The smart playlists kept on this device, as cards for the Library's
     * Playlists shelf — beside the server's, since to the listener they are
     * the same kind of thing. Each is worked out to be counted, and wears
     * the cover of its first track, a playlist having no art of its own.
     */
    private suspend fun localSmartCards(subsonic: SubsonicClient): List<ShelfItem> {
        SmartPlaylists.ensureLoaded()
        return SmartPlaylists.local.value.map { playlist ->
            val songs = SmartPlaylists.songsOf(playlist)
            ShelfItem(
                title = playlist.name,
                subtitle = "Smart playlist · ${songsLabel(songs.size)}",
                thumbnailUrl = songs.firstOrNull()?.coverArt?.let { subsonic.coverArtUrl(it) },
                videoId = null,
                browseId = playlist.browseId,
                isSmart = true,
            )
        }
    }

    private suspend fun genreShelf(
        subsonic: SubsonicClient,
        genres: List<SubsonicGenre>,
    ): HomeShelf? = coroutineScope {
        val items = genres
            .filter { it.songCount > 0 }
            .sortedByDescending { it.songCount }
            .take(GENRE_CARDS)
            .map { genre ->
                async {
                    ShelfItem(
                        title = genre.value,
                        subtitle = "${genre.songCount} songs",
                        thumbnailUrl = genreCover(subsonic, genre.value),
                        videoId = null,
                        browseId = genreBrowseId(genre.value),
                    )
                }
            }
            .awaitAll()
        HomeShelf(title = "Genres", items = items, layout = ShelfLayout.CARDS, kind = ShelfKind.GENRES)
            .takeIf { items.isNotEmpty() }
    }

    /** The cover of one of a genre's own songs — the tile's face. */
    private suspend fun genreCover(subsonic: SubsonicClient, genre: String): String? {
        // The synced library answers first: a tile whose genre the cache
        // holds costs no network. The URL is minted, not fetched — the
        // image itself loads when the card is drawn.
        val cached = SubsonicLibraryCache.songsByGenre(genre, 4).firstNotNullOfOrNull { row ->
            row.coverArt?.let { subsonic.coverArtUrl(it) }
                ?: row.parent?.let { subsonic.coverArtUrl(it) }
                ?: row.albumId?.let { subsonic.coverArtUrl(it) }
        }
        if (cached != null) return cached
        return runCatching { subsonic.songsByGenre(genre, count = 4) }
            .getOrDefault(emptyList())
            .firstNotNullOfOrNull { row ->
                row.coverArt?.let { subsonic.coverArtUrl(it) }
                    ?: row.parent?.let { subsonic.coverArtUrl(it) }
                    ?: row.albumId?.let { subsonic.coverArtUrl(it) }
            }
    }

    // ── Android Auto ────────────────────────────────────────────────────

    /**
     * The albums the car's Library folder lists, in one of the orderings the
     * home feed's album shelves read — the same query, shaped for the browse
     * tree. Empty without a server or when the read fails: the car shows an
     * empty folder rather than an error.
     */
    suspend fun autoAlbums(type: String, size: Int = 30): List<ShelfItem> {
        val subsonic = client() ?: return emptyList()
        return listedAlbums(subsonic, type, size).map { album ->
            ShelfItem(
                title = album.name,
                subtitle = album.artist,
                thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it) },
                videoId = null,
                browseId = albumBrowseId(album.id),
            )
        }
    }

    /**
     * What came into the library last, led by the few of it that read like
     * what the listener plays: among the [listed], a big import would bury
     * them. Only an AI can tell, for nobody has played these yet, and without
     * one, or with it off here, they stay as they came in.
     */
    private suspend fun addedShelf(listed: List<SubsonicAlbum>, subsonic: SubsonicClient, key: String): HomeShelf? {
        val fitting = if (!AppSettings.aiIn(AiPlace.RECENTLY_ADDED)) emptyList() else runCatching {
            Listener.of(key).fitting(listed.map { SubsonicLibraryCache.songsOfAlbum(it.id) }, Suggestions.named().take(MIX_POOL))
                .take(ADDED_LEADING)
                .map(listed::get)
        }.onFailure { TrackLog.w(TAG, "nothing to lead the new albums: ${it.message}") }.getOrDefault(emptyList())
        val leading = fitting.mapTo(HashSet()) { albumBrowseId(it.id) }
        val shelf = albumShelf("Recently added", (fitting + listed).distinctBy { it.id }.take(ADDED_CARDS), subsonic, ShelfKind.RECENTLY_ADDED)
        return shelf?.copy(items = shelf.items.map { it.copy(byAi = it.browseId in leading) })
    }

    private fun albumShelf(
        title: String,
        albums: List<SubsonicAlbum>,
        subsonic: SubsonicClient,
        kind: ShelfKind,
    ): HomeShelf? {
        val items = albums.map { album ->
            ShelfItem(
                title = album.name,
                subtitle = album.artist,
                thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it) },
                videoId = null,
                browseId = albumBrowseId(album.id),
            )
        }
        return HomeShelf(title = title, items = items, kind = kind).takeIf { items.isNotEmpty() }
    }

    /** These rows, the ones an AI brought in wearing its mark. */
    private fun List<Song>.markedIn(chosen: Collection<String>?): List<Song> =
        if (chosen.isNullOrEmpty()) this else map { it.copy(byAi = trackIdOf(it) in chosen) }

    private fun songShelf(title: String, songs: List<Song>, layout: ShelfLayout, kind: ShelfKind): HomeShelf? {
        val items = songs.map { song ->
            ShelfItem(
                title = song.title,
                subtitle = song.artist,
                thumbnailUrl = song.thumbnailUrl,
                videoId = song.videoId,
                browseId = null,
                byAi = song.byAi,
            )
        }
        return HomeShelf(title = title, items = items, layout = layout, kind = kind).takeIf { items.isNotEmpty() }
    }

    /** The home screen's own name for its lead list, which it lays out in two columns. */
    const val RECENTS_TITLE = "Recents"
    const val RECENT_ROWS = 12
    /** How far back the History page goes. */
    private const val HISTORY_ROWS = 150
    /** How many of the server's recently played albums [albumPlays] walks. */
    private const val SERVER_RECENT_ALBUMS = 8
    /** How old the server's plays may be before a visit asks for them again. */
    const val PLAYS_FRESH_MS = 30_000L
    /** The rows of one read of the plays: a visit's, and the first ever's. */
    private const val PLAYS_PAGE = 60
    private const val PLAYS_FIRST_PAGE = 500
    private const val PLAYS_MAX = 5_000
    private const val QUICK_PICK_ROWS = 12
    private const val ARTIST_CARDS = 12

    // How deep each shelf the listening fills draws from, how flat the draw
    // is (see [Taste.draw]), and how much of it is shown.
    private const val SHELF_LEAST = 4
    private const val SHELF_ALBUMS = 12
    private const val MORE_FROM_AMONG = 15
    private const val MORE_FROM_EASE = 5.0
    private const val MORE_FROM_LEAST = 3
    private const val MORE_FROM_SHELVES = 3
    private const val STATIONS_AMONG = 25
    private const val STATION_CARDS = 8
    private const val QUICK_PICK_AMONG = 200
    private const val QUICK_PICK_EASE = 40.0
    private const val FORGOTTEN_PLAYS = 5L
    private const val FORGOTTEN_DAYS = 75L
    private const val FORGOTTEN_AMONG = 250
    private const val FORGOTTEN_EASE = 60.0
    private const val GENRE_SHELVES = 4
    private const val GENRE_SHELVES_AMONG = 6
    private const val GENRE_SHELVES_EASE = 2.0
    private const val GENRE_ALBUM_EASE = 10.0
    private const val NEW_ROWS = 16
    private const val GENRE_CARDS = 10
    private const val MIX_CARDS = 8
    private const val MOMENT_ROWS = 16
    private const val AUTO_BILLED = 4

    /**
     * One artist, album or playlist page, as the app's detail router reads
     * it. The id carries a prefix — see the `*BrowseId` builders — so a
     * Subsonic page can never collide with a YouTube browse id, and the
     * router can tell which backend to ask without a second field.
     */
    suspend fun detailPage(browseId: String): Result<DetailPage> {
        val remote = detailPageRemote(browseId)
        if (remote.isSuccess) return remote
        // Offline, or the page failed: the cache answers for what it holds.
        return detailPageFromCache(browseId)?.let { Result.success(it) } ?: remote
    }

    /** The page as the cache can build it, or null when it holds nothing by this id. */
    suspend fun detailPageFromCache(browseId: String): DetailPage? =
        withContext(Dispatchers.Default) { detailFromLibrary(browseId) }

    private suspend fun detailFromLibrary(browseId: String): DetailPage? {
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        if (!SubsonicLibraryCache.hasData()) return null
        val subsonic = client() ?: return null
        val key = serverKey(subsonic)
        val songsOf = { rows: List<SubsonicSong> ->
            UiState.Success(rows.map { row -> SubsonicSongs.songOf(row, key, subsonic) })
        }
        return when {
            browseId.startsWith(ALBUM_PREFIX) -> {
                val id = entityOf(browseId) ?: return null
                val album = SubsonicLibraryCache.albumById(id) ?: return null
                val rows = SubsonicLibraryCache.songsOfAlbum(id)
                DetailPage(
                    browseId = browseId,
                    title = album.name,
                    subtitle = album.artist,
                    thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it, headerArt) },
                    songs = songsOf(rows),
                    type = BrowseType.ALBUM,
                    album = AlbumFactsReader.of(album, rows, subsonic, key),
                )
            }
            browseId.startsWith(ARTIST_PREFIX) -> {
                val id = entityOf(browseId) ?: return null
                val albums = SubsonicLibraryCache.albumsOfArtist(id)
                // The server's artist list is of album artists; one who only
                // appears on others' records is still a page a track links to.
                val artist = SubsonicLibraryCache.artistById(id)
                    ?: SubsonicLibraryCache.cachedSongs().firstOrNull { it.artistId == id }
                        ?.let { SubsonicArtist(id = id, name = it.artist.orEmpty(), albumCount = albums.size) }
                    ?: return null
                val meta = SubsonicLibraryCache.ytArtistOf(id)
                val own = SubsonicLibraryCache.cachedSongs().filter { it.artistId == id }
                // The list the live page will show, from the ranking as last
                // read, so it doesn't change length under whoever opened it.
                val artistRows = topSongsOf(rankedFromCache(id), own)
                    .map { row -> SubsonicSongs.songOf(row, key, subsonic) }
                val (topRelease, shelves) = artistReleaseShelves(subsonic, id, albums)
                DetailPage(
                    browseId = browseId,
                    title = artist.name,
                    subtitle = meta?.monthlyListenerCount ?: "${artist.albumCount} albums",
                    thumbnailUrl = meta?.thumbnailUrl
                        ?: artist.artistImageUrl
                        ?: artist.coverArt?.let { subsonic.coverArtUrl(it, headerArt) },
                    songs = UiState.Success(artistRows),
                    type = BrowseType.ARTIST,
                    topRelease = topRelease,
                    sections = shelves,
                    description = meta?.description,
                )
            }
            browseId.startsWith(PLAYLIST_PREFIX) -> {
                val id = entityOf(browseId) ?: return null
                val playlist = SubsonicLibraryCache.cachedPlaylists().firstOrNull { it.id == id } ?: return null
                DetailPage(
                    browseId = browseId,
                    title = playlist.name,
                    subtitle = playlistSubtitle(playlist),
                    thumbnailUrl = playlist.coverArt?.let { subsonic.coverArtUrl(it, headerArt) },
                    songs = songsOf(SubsonicLibraryCache.songsOfPlaylist(id)),
                    type = BrowseType.PLAYLIST,
                    description = playlist.comment,
                )
            }
            browseId.startsWith(GENRE_PREFIX) -> {
                // A genre page from the synced library — the live read stands
                // over it when it lands, as an album's does.
                val genre = entityOf(browseId) ?: return null
                val rows = SubsonicLibraryCache.songsByGenre(genre, GENRE_PAGE_ROWS)
                if (rows.isEmpty()) return null
                val songs = rows.map { row -> SubsonicSongs.songOf(row, key, subsonic) }
                DetailPage(
                    browseId = browseId,
                    title = genre,
                    subtitle = "${songs.size} songs",
                    thumbnailUrl = songs.firstOrNull()?.thumbnailUrl,
                    songs = UiState.Success(songs),
                    type = BrowseType.PLAYLIST,
                )
            }
            else -> null
        }
    }

    private suspend fun detailPageRemote(browseId: String): Result<DetailPage> = runCatching {
        val subsonic = client()
            ?: return@runCatching DetailPage(
                browseId = browseId,
                title = "",
                subtitle = "",
                thumbnailUrl = null,
                songs = UiState.Error("No Subsonic server configured"),
                type = BrowseType.OTHER,
            )
        val key = serverKey(subsonic)
        when {
            browseId.startsWith(ALBUM_PREFIX) -> albumPage(subsonic, key, browseId)
            browseId.startsWith(PLAYLIST_PREFIX) -> playlistPage(subsonic, key, browseId)
            browseId.startsWith(LOCAL_SMART_PREFIX) -> localSmartPage(subsonic, key, browseId)
            browseId.startsWith(ARTIST_PREFIX) -> artistPage(subsonic, key, browseId)
            // The artist page's Liked songs wears the artist's own cover, not
            // the first track's sleeve the generic mix page would reach for.
            browseId.startsWith(MIX_PREFIX) && SubsonicSongs.mixOf(browseId)?.second?.startsWith("liked:") == true ->
                likedSongsPage(subsonic, browseId)
            browseId.startsWith(MIX_PREFIX) -> mixPage(browseId, mixSongs(browseId))
            browseId.startsWith(GENRE_PREFIX) -> genrePage(subsonic, key, browseId)
            else -> throw NoSuchElementException("not a Subsonic browse id: $browseId")
        }
    }

    /**
     * The Liked songs page: this account's starred tracks by one artist, in
     * the starred list's own order, wearing the artist's cover the way the
     * card that opens it does.
     */
    private suspend fun likedSongsPage(subsonic: SubsonicClient, browseId: String): DetailPage {
        val artistId = SubsonicSongs.mixOf(browseId)?.second?.removePrefix("liked:")
            ?: throw NoSuchElementException("not a liked list: $browseId")
        val songs = SubsonicLibraryCache.cachedStarred()
            .filter { it.artistId == artistId }
            .map { row -> SubsonicSongs.songOf(row, serverKey(subsonic), subsonic) }
        val artist = SubsonicLibraryCache.artistById(artistId)
        return DetailPage(
            browseId = browseId,
            title = SubsonicSongs.mixOf(browseId)?.first ?: "Liked songs",
            subtitle = listOfNotNull(
                artist?.name,
                "${songs.size} songs".takeIf { songs.isNotEmpty() },
            ).joinToString(" · "),
            thumbnailUrl = artistLikedSongsArtwork(artistId),
            songs = UiState.Success(songs),
            type = BrowseType.PLAYLIST,
        )
    }

    /** Writes a live answer through to the cache; a full disk must not cost the page being opened. */
    private suspend fun keep(store: suspend () -> Unit) {
        runCatching { store() }.onFailure { TrackLog.w(TAG, "library cache not written: ${it.message}") }
    }

    private suspend fun albumPage(
        subsonic: SubsonicClient,
        key: String,
        browseId: String,
    ): DetailPage {
        val album = subsonic.album(browseId.removePrefix(ALBUM_PREFIX))
            ?: throw NoSuchElementException("album not found")
        // For the editions and the albums around it, which are the cache's.
        SubsonicLibraryCache.ensureLoaded()
        // What was just read is what the page should open on offline.
        if (album.song.isNotEmpty()) keep { SubsonicLibraryCache.storeSongs(album.id, album.song) }
        return DetailPage(
            browseId = browseId,
            title = album.name,
            subtitle = album.artist,
            thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it, headerArt) },
            songs = UiState.Success(
                album.song.map { row -> SubsonicSongs.songOf(row, key, subsonic) },
            ),
            type = BrowseType.ALBUM,
            album = AlbumFactsReader.of(album, album.song, subsonic, key),
        )
    }

    private suspend fun playlistPage(
        subsonic: SubsonicClient,
        key: String,
        browseId: String,
    ): DetailPage {
        val playlist = subsonic.playlist(browseId.removePrefix(PLAYLIST_PREFIX))
            ?: throw NoSuchElementException("playlist not found")
        keep { SubsonicLibraryCache.storePlaylistSongs(playlist.id, playlist.entry) }
        // The server evaluates a smart playlist's rules on the way to this
        // answer — the list is whatever its rules hold right now. Its line
        // under the title names what it is rather than counting: the header
        // counts the tracks itself.
        val smart = SmartPlaylists.isOnServer(playlist.id)
        return DetailPage(
            browseId = browseId,
            title = playlist.name,
            subtitle = if (smart) "Smart playlist" else playlistSubtitle(playlist),
            thumbnailUrl = playlist.coverArt?.let { subsonic.coverArtUrl(it, headerArt) },
            songs = UiState.Success(
                playlist.entry.map { row -> SubsonicSongs.songOf(row, key, subsonic) },
            ),
            type = BrowseType.PLAYLIST,
            description = playlist.comment,
        )
    }

    /**
     * A smart playlist kept on this device: its tracks are the synced library
     * run through its rules, here and now. No server is asked, which is the
     * point of it — the one behind it has no rules of its own.
     */
    private suspend fun localSmartPage(subsonic: SubsonicClient, key: String, browseId: String): DetailPage {
        SmartPlaylists.ensureLoaded()
        val playlist = SmartPlaylists.localOf(browseId) ?: throw NoSuchElementException("no such smart playlist")
        val rows = SmartPlaylists.songsOf(playlist)
        return DetailPage(
            browseId = browseId,
            title = playlist.name,
            subtitle = "Smart playlist",
            thumbnailUrl = rows.firstOrNull()?.coverArt?.let { subsonic.coverArtUrl(it, headerArt) },
            songs = UiState.Success(rows.map { row -> SubsonicSongs.songOf(row, key, subsonic) }),
            type = BrowseType.PLAYLIST,
            description = playlist.comment.ifBlank { null },
        )
    }

    /** YouTube's ranking of an artist's songs as last read, as far as the library holds them. */
    private fun rankedFromCache(artistId: String): List<SubsonicSong> =
        SubsonicLibraryCache.ytArtistOf(artistId)?.popularIds.orEmpty().mapNotNull(SubsonicLibraryCache::songById)

    /**
     * An artist's Top songs: the ones YouTube ranks that the library holds,
     * in its order, and then the rest of the library's by how often this
     * account has played them, up to the page's length. YouTube's list alone
     * was three songs long for an artist whose hits aren't on the server.
     *
     * One song is on the page once, however many releases carry it.
     */
    internal fun topSongsOf(ranked: List<SubsonicSong>, own: List<SubsonicSong>): List<SubsonicSong> =
        (
            ranked + own.sortedWith(
                compareByDescending<SubsonicSong> { ServerPlays.countOf(it) }.thenByDescending { it.year ?: 0 },
            )
            )
            .distinctBy { it.title.trim().lowercase() }
            .take(MAX_ARTIST_PAGE_SONGS)

    private suspend fun artistPage(
        subsonic: SubsonicClient,
        key: String,
        browseId: String,
    ): DetailPage {
        val artist = subsonic.artist(browseId.removePrefix(ARTIST_PREFIX))
            ?: throw NoSuchElementException("artist not found")
        val info = runCatching { subsonic.artistInfo(artist.id) }.getOrNull()
        val albums = artist.album
        // YouTube still knows one thing the server doesn't: which of an
        // artist's songs are the popular ones. Its ranking is read here and
        // answered with the library's own rows, so the order is YouTube's
        // and every track on the page is the server's — see [artistMetadata].
        val metadata = artistMetadata(artist, subsonic, key)
        SubsonicLibraryCache.ensureSongsLoaded()
        val ranked = metadata?.popular ?: rankedFromCache(artist.id)
        val songs = topSongsOf(ranked, SubsonicLibraryCache.cachedSongs().filter { it.artistId == artist.id })
            .map { row -> SubsonicSongs.songOf(row, key, subsonic) }
        val (topRelease, shelves) = artistReleaseShelves(subsonic, artist.id, albums)
        return DetailPage(
            browseId = browseId,
            title = artist.name,
            subtitle = metadata?.monthlyListenerCount ?: "${artist.albumCount} albums",
            thumbnailUrl = artist.artistImageUrl
                ?: metadata?.thumbnailUrl
                ?: artist.coverArt?.let { subsonic.coverArtUrl(it, headerArt) },
            songs = UiState.Success(songs),
            type = BrowseType.ARTIST,
            topRelease = topRelease,
            sections = buildList {
                addAll(shelves)
                // AudioMuse's suggestion of this artist's sonic neighbours —
                // a network answer, so it belongs to the live page only; the
                // offline page simply goes without the section.
                similarArtistShelf(subsonic, artist)?.let { add(it) }
            },
            description = info?.biography ?: metadata?.description,
            monthlyListenerCount = metadata?.monthlyListenerCount,
        )
    }

    /**
     * The release shelves every artist page carries, live or offline, plus
     * the card pulled out above the top songs: the artist's own albums
     * newest first, whose first is the page's latest release; the other
     * releases the artist appears on; the playlists holding one of their
     * tracks. Everything but the cover-art URLs comes from the cache, so
     * the offline page carries the same shelves the live one does.
     */
    /** The release kinds the app tells apart, and the sizes they are told apart by.
     *
     * The API has no release kind, so a track count stands in — the usual
     * sizes. The same reading names the latest-release card's caption and
     * splits the artist page's discography.
     */
    private enum class ReleaseKind {
        SINGLE, EP, ALBUM;

        val label: String get() = name.lowercase().replaceFirstChar { it.uppercase() }
    }

    private fun SubsonicAlbum.releaseKind(): ReleaseKind = when {
        songCount <= 2 -> ReleaseKind.SINGLE
        songCount <= 6 -> ReleaseKind.EP
        else -> ReleaseKind.ALBUM
    }

    private fun artistReleaseShelves(
        subsonic: SubsonicClient,
        artistId: String,
        albums: List<SubsonicAlbum>,
    ): Pair<ShelfItem?, List<HomeShelf>> {
        // Newest first — the original app's order, and what makes the first
        // release the page's latest-release card. sortedByDescending is
        // stable, so year-less albums keep the server's own order among
        // their equals rather than shuffling between reads.
        val sorted = albums.sortedByDescending { it.year ?: 0 }
        fun albumItem(album: SubsonicAlbum, subtitle: String) = ShelfItem(
            title = album.name,
            subtitle = subtitle,
            thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it) },
            videoId = null,
            browseId = albumBrowseId(album.id),
        )
        val latest = sorted.firstOrNull()
        // The card's own line names the kind as well as the year — "Single ·
        // 2025" — which is also what the card's Recent Single/EP/Album caption
        // reads (DetailScreen.recentLabel).
        val topRelease = latest?.let { album ->
            albumItem(album, listOfNotNull(album.releaseKind().label, album.year?.toString()).joinToString(" · "))
        }
        // The discography splits at the kind: full albums first, then the
        // singles and EPs on their own shelf — the way the original app's
        // artist pages read, and what the one mixed "Albums" shelf buried.
        val albumReleases = sorted.filter { it.releaseKind() == ReleaseKind.ALBUM }
        val shortReleases = sorted.filter { it.releaseKind() != ReleaseKind.ALBUM }
        val shelves = buildList {
            if (albumReleases.isNotEmpty()) {
                add(
                    HomeShelf(
                        title = "Albums",
                        items = albumReleases.map { album ->
                            albumItem(
                                album,
                                listOfNotNull(
                                    "${album.songCount} songs".takeIf { album.songCount > 0 },
                                    album.year?.toString(),
                                ).joinToString(" · "),
                            )
                        },
                    ),
                )
            }
            if (shortReleases.isNotEmpty()) {
                add(
                    HomeShelf(
                        title = "Singles & EPs",
                        items = shortReleases.map { album ->
                            albumItem(
                                album,
                                listOfNotNull(
                                    album.releaseKind().label.takeIf { album.songCount > 0 },
                                    album.year?.toString(),
                                ).joinToString(" · "),
                            )
                        },
                    ),
                )
            }
            // The rest of the library's releases the artist appears on:
            // compilations and soundtracks, where the track names them and
            // the album does not. A scan of the synced tracks by artist id,
            // against each album's own — nothing the server can be asked
            // in one call.
            val featured = SubsonicLibraryCache.cachedSongs().asSequence()
                .filter { it.artistId == artistId }
                .mapNotNull { song -> song.albumId?.let { id -> SubsonicLibraryCache.albumById(id) } }
                .filter { it.artistId != artistId }
                .distinctBy { it.id }
                .sortedByDescending { it.year ?: 0 }
                .toList()
            if (featured.isNotEmpty()) {
                add(
                    HomeShelf(
                        title = "Featured on",
                        items = featured.map { album ->
                            albumItem(
                                album,
                                listOfNotNull(
                                    album.artist.takeIf { it.isNotBlank() },
                                    album.year?.toString(),
                                ).joinToString(" · "),
                            )
                        },
                    ),
                )
            }
            // Playlists holding one of the artist's tracks — the whole sync
            // keeps every playlist's songs, so the answer is exact and local.
            val onPlaylists = SubsonicLibraryCache.cachedPlaylists().filter { playlist ->
                SubsonicLibraryCache.songsOfPlaylist(playlist.id).any { it.artistId == artistId }
            }
            if (onPlaylists.isNotEmpty()) {
                add(
                    HomeShelf(
                        title = "Playlists",
                        items = onPlaylists.map { playlist ->
                            playlistCard(playlist, subsonic)
                        },
                    ),
                )
            }
        }
        return topRelease to shelves
    }

    /** How many rows the similar-artists answer asks for, to survive the credit noise. */
    private const val SIMILAR_ARTISTS_ASK = 100

    /** How many suggestions the shelf shows. */
    private const val SIMILAR_ARTISTS_KEEP = 12

    /** Splits a track credit into its primary artist and the rest. */
    private val creditSplit = Regex("""\s+(?:feat\.?|featuring|ft\.?|with)\s+""", RegexOption.IGNORE_CASE)

    /**
     * AudioMuse's answer to "who sounds like this artist", as a shelf.
     *
     * The endpoint names *track credits*, not artist pages — "X feat. Y"
     * rows — so each credit is collapsed to its primary artist, the seed's
     * own credits are dropped by name, and what survives is matched to the
     * library's artists, since only those lead anywhere. Ties keep the
     * closest answer per artist; the ranking is divergence, the sonic
     * distance the server measured.
     *
     * Without AudioMuse, the library's own genres answer the same question —
     * see [genreSimilarArtistShelf].
     */
    private suspend fun similarArtistShelf(subsonic: SubsonicClient, seed: SubsonicArtist): HomeShelf? {
        val muse = audiomuse() ?: return genreSimilarArtistShelf(subsonic, seed)
        val rows = runCatching { muse.similarArtists(seed.id, limit = SIMILAR_ARTISTS_ASK) }
            .getOrNull()
            .takeIf { !it.isNullOrEmpty() }
            ?: return genreSimilarArtistShelf(subsonic, seed)
        val seedName = seed.name.trim().lowercase()
        val byName = SubsonicLibraryCache.cachedArtists().associateBy { it.name.trim().lowercase() }
        val best = LinkedHashMap<String, Pair<SubsonicArtist, Double>>()
        for (row in rows) {
            val credit = row.artist.trim()
            if (credit.isEmpty() || credit.lowercase().startsWith(seedName)) continue
            val match = byName[credit.lowercase()]
                ?: byName[creditSplit.split(credit).first().trim().lowercase()]
                ?: continue
            if (match.id == seed.id) continue
            val held = best[match.id]
            if (held == null || row.divergence < held.second) best[match.id] = match to row.divergence
        }
        val items = best.values
            .sortedBy { it.second }
            .take(SIMILAR_ARTISTS_KEEP)
            .map { (artist, _) ->
                ShelfItem(
                    title = artist.name,
                    subtitle = "${artist.albumCount} albums",
                    thumbnailUrl = artist.artistImageUrl
                        ?: artist.coverArt?.let { subsonic.coverArtUrl(it) },
                    videoId = null,
                    browseId = artistBrowseId(artist.id),
                )
            }
        if (items.isEmpty()) return null
        return HomeShelf(title = "Fans might also like", items = items)
    }

    /**
     * The shelf without AudioMuse: artists of the same genres. The seed's
     * genres are read off its own tracks — albums standing in when it has
     * none — and the library's artists rank by how much of those genres
     * they carry, the tag neighbourhood in place of a measurement of sound.
     * Exact and offline; an artist the library cannot open is not drawn.
     */
    private fun genreSimilarArtistShelf(subsonic: SubsonicClient, seed: SubsonicArtist): HomeShelf? {
        fun genreOf(raw: String?): String? =
            raw?.trim()?.takeIf { it.isNotBlank() }?.lowercase()

        val seedGenres = SubsonicLibraryCache.cachedSongs()
            .asSequence()
            .filter { it.artistId == seed.id }
            .mapNotNull { genreOf(it.genre) }
            .toSet()
            .ifEmpty {
                SubsonicLibraryCache.cachedAlbums()
                    .asSequence()
                    .filter { it.artistId == seed.id }
                    .mapNotNull { genreOf(it.genre) }
                    .toSet()
            }
            .ifEmpty { return null }

        // Every library artist's tracks sitting in one of the seed's
        // genres, counted: presence in the neighbourhood is the ranking.
        val scores = HashMap<String, Int>()
        for (song in SubsonicLibraryCache.cachedSongs()) {
            val genre = genreOf(song.genre) ?: continue
            if (genre !in seedGenres) continue
            val artistId = song.artistId ?: continue
            if (artistId == seed.id) continue
            scores.merge(artistId, 1, Int::plus)
        }
        val items = scores.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .mapNotNull { SubsonicLibraryCache.artistById(it.key) }
            .take(SIMILAR_ARTISTS_KEEP)
            .map { artist ->
                ShelfItem(
                    title = artist.name,
                    subtitle = "${artist.albumCount} albums",
                    thumbnailUrl = artist.artistImageUrl
                        ?: artist.coverArt?.let { subsonic.coverArtUrl(it) },
                    videoId = null,
                    browseId = artistBrowseId(artist.id),
                )
            }
        return items.takeIf { it.isNotEmpty() }?.let { HomeShelf(title = "Fans might also like", items = it) }
    }

    /** A mix card's page: the mix's tracks, as a page — see [mixSongs]. */
    private fun mixPage(
        browseId: String,
        songs: List<Song>,
    ): DetailPage = DetailPage(
        browseId = browseId,
        title = SubsonicSongs.mixOf(browseId)?.first ?: "Mix",
        subtitle = "${songs.size} songs",
        thumbnailUrl = songs.firstOrNull()?.thumbnailUrl,
        songs = UiState.Success(songs),
        type = BrowseType.PLAYLIST,
    )

    /** A genre card's page: the library's own songs under that genre. */
    private suspend fun genrePage(
        subsonic: SubsonicClient,
        key: String,
        browseId: String,
    ): DetailPage {
        val genre = entityOf(browseId) ?: throw NoSuchElementException("not a genre: $browseId")
        val songs = subsonic.songsByGenre(genre, count = GENRE_PAGE_ROWS)
            .map { row -> SubsonicSongs.songOf(row, key, subsonic) }
        return DetailPage(
            browseId = browseId,
            title = genre,
            subtitle = "${songs.size} songs",
            thumbnailUrl = songs.firstOrNull()?.thumbnailUrl,
            songs = UiState.Success(songs),
            type = BrowseType.PLAYLIST,
        )
    }

    private const val MIX_PAGE_ROWS = 40
    private const val GENRE_PAGE_ROWS = 60

    /** The Song Path length a creator asks for when none was picked. */
    const val PATH_DEFAULT_STEPS = 25

    /** What YouTube adds to a library artist's page. */
    internal data class ArtistMetadata(
        val popular: List<SubsonicSong>,
        val thumbnailUrl: String?,
        val description: String?,
        val monthlyListenerCount: String?,
    )

    /**
     * The artist's popular ranking, as the library's own tracks.
     *
     * YouTube's artist page lists its songs most-played first. Each of them is
     * matched — by [TrackMatcher], on title, artist and length — against the
     * server's songs by the same artist, and only the ones held are kept, in
     * YouTube's order. A track the library lacks is left out rather than
     * shown as a YouTube row that could not play. Nothing here opens a
     * stream; it is the metadata YouTube is still asked for.
     */
    internal suspend fun artistMetadata(
        artist: SubsonicArtist,
        subsonic: SubsonicClient,
        key: String,
    ): ArtistMetadata? = runCatching {
        val page = youtubeArtistPage(artist.name) ?: return@runCatching null
        // The synced copy names all of the artist's songs; the search stops
        // at two hundred, other artists' among them.
        SubsonicLibraryCache.ensureSongsLoaded()
        val byArtist = SubsonicLibraryCache.cachedSongs().filter { it.artistId == artist.id }.ifEmpty {
            runCatching {
                subsonic.search(artist.name, songCount = 200, artistCount = 0, albumCount = 0).song
                    .filter { it.artistId == artist.id }
            }.getOrDefault(emptyList())
        }
        val rowOf = byArtist.associateBy { row -> SubsonicSongs.packedId(key, row.id) }
        val rows = byArtist.map { row -> SubsonicSongs.songOf(row, key, subsonic) }
        val popular = page.songs.take(ARTIST_POPULAR_LIMIT)
            .mapNotNull { hit -> TrackMatcher.best(rows, TrackMatcher.targetOf(hit)) }
            .mapNotNull { rowOf[it.videoId] }
            .distinctBy { it.id }
        if (popular.isEmpty()) TrackLog.d(TAG, "YouTube ranking came back empty for ${artist.name}")
        // Kept with the offline library, so the artist page opens ranked
        // from the cache and this network read is only a refresh.
        SubsonicLibraryCache.storeYtArtist(
            SubsonicLibraryCache.YtArtistMeta(
                artistId = artist.id,
                popularIds = popular.map { it.id },
                thumbnailUrl = page.thumbnailUrl,
                description = page.description,
                monthlyListenerCount = page.monthlyListenerCount,
                fetchedAt = System.currentTimeMillis(),
            ),
        )
        ArtistMetadata(
            popular = popular,
            thumbnailUrl = page.thumbnailUrl,
            description = page.description,
            monthlyListenerCount = page.monthlyListenerCount,
        )
    }.getOrNull()

    /** The artist's YouTube page, found by name — or null when it has none. */
    private suspend fun youtubeArtistPage(name: String): ArtistPage? {
        val rows = YtMusicRepository.searchPage(name, SearchFilter.ARTISTS)
            .getOrNull()
            ?.rows
            .orEmpty()
            .filterIsInstance<SearchResult.Browse>()
            .map { it.item }
        val browseId = rows.firstOrNull { it.title.trim().equals(name.trim(), ignoreCase = true) }?.browseId
            // The search's top artist hit stands in when YouTube styles the
            // name differently — a wrong artist's popular songs fail the
            // match against the server's rows and drop out anyway.
            ?: rows.firstOrNull()?.browseId
        if (browseId == null) TrackLog.d(TAG, "no YouTube artist page for \"$name\"")
        return browseId?.let { YtMusicRepository.artistPage(it).getOrNull() }
    }

    private const val ARTIST_POPULAR_LIMIT = 20

    // ── Search ──────────────────────────────────────────────────────────

    /**
     * The library's own answer to a search, in the app's search-row shapes.
     * Songs, artists and albums all come back from one search3 call, and
     * the caller merges them with YouTube's own results however the mode
     * says.
     */
    /**
     * The library's own answer to a search, as the app's search-row shapes.
     *
     * [filter] says which shapes: songs, artists or albums each come from the
     * one search3 call, with the other two asked for at zero; playlists are
     * not something the API searches, so the listener's own are matched by
     * name. [SearchFilter.ALL] and [SearchFilter.LIBRARY] ask for everything
     * — the listener's library *is* what a "Library" search should look
     * through. A filter the library has nothing to answer (Videos) answers
     * with nothing, which the screen shows as no results.
     */
    suspend fun search(
        query: String,
        filter: SearchFilter = SearchFilter.ALL,
    ): Result<List<SearchResult>> {
        val remote = searchRemote(query, filter)
        if (remote.isSuccess) return remote
        // Offline: the cache answers what it holds, nothing more.
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        if (!SubsonicLibraryCache.hasData() || query.isBlank()) return remote
        val subsonic = client() ?: return remote
        val key = serverKey(subsonic)
        val everything = filter == SearchFilter.ALL || filter == SearchFilter.LIBRARY
        val rows = buildList {
            if (everything || filter == SearchFilter.SONGS) {
                SubsonicLibraryCache.searchSongs(query, 25).forEach {
                    add(SearchResult.Track(SubsonicSongs.songOf(it, key, subsonic)))
                }
            }
            if (everything || filter == SearchFilter.ARTISTS) {
                SubsonicLibraryCache.searchArtists(query, 12).forEach { artist ->
                    add(SearchResult.Browse(BrowseItem(
                        browseId = artistBrowseId(artist.id),
                        title = artist.name,
                        subtitle = "${artist.albumCount} albums",
                        thumbnailUrl = artist.artistImageUrl ?: artist.coverArt?.let { subsonic.coverArtUrl(it) },
                        type = BrowseType.ARTIST,
                    )))
                }
            }
            if (everything || filter == SearchFilter.ALBUMS) {
                SubsonicLibraryCache.searchAlbums(query, 12).forEach { album ->
                    add(SearchResult.Browse(BrowseItem(
                        browseId = albumBrowseId(album.id),
                        title = album.name,
                        subtitle = album.artist,
                        thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it) },
                        type = BrowseType.ALBUM,
                    )))
                }
            }
            if (everything || filter == SearchFilter.PLAYLISTS) {
                SubsonicLibraryCache.playlistsByName(query).forEach { playlist ->
                    add(SearchResult.Browse(BrowseItem(
                        browseId = playlistBrowseId(playlist.id),
                        title = playlist.name,
                        subtitle = playlistSubtitle(playlist),
                        thumbnailUrl = playlist.coverArt?.let { subsonic.coverArtUrl(it) },
                        type = BrowseType.PLAYLIST,
                    )))
                }
            }
        }
        return Result.success(rows)
    }

    private suspend fun searchRemote(
        query: String,
        filter: SearchFilter = SearchFilter.ALL,
    ): Result<List<SearchResult>> = runCatching {
        if (query.isBlank()) return@runCatching emptyList()
        val subsonic = client() ?: return@runCatching emptyList()
        val key = serverKey(subsonic)
        val everything = filter == SearchFilter.ALL || filter == SearchFilter.LIBRARY
        val songs = everything || filter == SearchFilter.SONGS
        val albums = everything || filter == SearchFilter.ALBUMS
        val artists = everything || filter == SearchFilter.ARTISTS
        val playlists = everything || filter == SearchFilter.PLAYLISTS

        val results = coroutineScope {
            val found = async {
                // Allowed to fail: that is what sends [search] to the cache.
                subsonic.search(
                    query,
                    songCount = if (songs) SEARCH_SONGS else 0,
                    artistCount = if (artists) SEARCH_ARTISTS else 0,
                    albumCount = if (albums) SEARCH_ALBUMS else 0,
                )
            }
            val lists = async {
                if (!playlists) emptyList()
                else listedPlaylists(subsonic)
                    .filter { it.name.contains(query, ignoreCase = true) }
            }
            awaitAll(found, lists)
            found.await() to lists.await()
        }
        val page = results.first
        val track = { row: SubsonicSong -> SearchResult.Track(SubsonicSongs.songOf(row, key, subsonic)) }
        val album = { it: SubsonicAlbum ->
            SearchResult.Browse(
                BrowseItem(
                    browseId = albumBrowseId(it.id),
                    title = it.name,
                    subtitle = it.artist,
                    thumbnailUrl = it.coverArt?.let { subsonic.coverArtUrl(it) },
                    type = BrowseType.ALBUM,
                ),
            )
        }
        val artist = { it: SubsonicArtist ->
            SearchResult.Browse(
                BrowseItem(
                    browseId = artistBrowseId(it.id),
                    title = it.name,
                    subtitle = "${it.albumCount} albums",
                    thumbnailUrl = it.artistImageUrl ?: it.coverArt?.let { subsonic.coverArtUrl(it) },
                    type = BrowseType.ARTIST,
                ),
            )
        }
        val playlist = { it: SubsonicPlaylist ->
            SearchResult.Browse(
                BrowseItem(
                    browseId = playlistBrowseId(it.id),
                    title = it.name,
                    subtitle = playlistSubtitle(it),
                    thumbnailUrl = it.coverArt?.let { subsonic.coverArtUrl(it) },
                    type = BrowseType.PLAYLIST,
                ),
            )
        }
        buildList {
            if (songs) page.song.forEach { add(track(it)) }
            if (artists) page.artist.forEach { add(artist(it)) }
            if (albums) page.album.forEach { add(album(it)) }
            results.second.forEach { add(playlist(it)) }
        }
    }

    private const val SEARCH_SONGS = 25
    private const val SEARCH_ARTISTS = 12
    private const val SEARCH_ALBUMS = 12

    // ── Explore (genres) ────────────────────────────────────────────────

    /**
     * The genre buttons of the Explore tab, as the app's [MoodGenreSection]
     * rows. These are the library's own genres, sized by how much of it
     * they hold — the explore page of a personal server shows what the
     * listener actually owns, not every genre that exists.
     */
    suspend fun moodsAndGenres(): Result<List<MoodGenreSection>> = runCatching {
        val subsonic = client() ?: return@runCatching emptyList()
        val genres = runCatching { subsonic.genres() }
            .getOrElse {
                SubsonicLibraryCache.ensureLoaded()
                SubsonicLibraryCache.ensureSongsLoaded()
                val counts = SubsonicLibraryCache.cachedSongs().groupingBy { it.genre.orEmpty() }.eachCount()
                SubsonicLibraryCache.cachedGenres().map { SubsonicGenre(value = it, songCount = counts[it] ?: 0) }
            }
            .sortedByDescending { it.songCount }
        listOf(
            MoodGenreSection(
                title = "Genres",
                items = genres.map { genre ->
                    MoodGenre(
                        title = genre.value,
                        browseId = genreBrowseId(genre.value),
                        params = null,
                    )
                },
            ),
        )
    }

    /** The songs behind one genre button. */
    suspend fun moodSongs(genre: String): Result<List<Song>> = runCatching {
        val subsonic = client() ?: return@runCatching emptyList()
        val key = serverKey(subsonic)
        // The genre's answer is the server's own order, stable across calls —
        // the same fifty songs would stand on the page forever. A deeper read
        // and the day's window turn it daily while keeping it steady within
        // the day, the way the mood mixes turn.
        val page = 50
        val pool = runCatching { subsonic.songsByGenre(genre, count = page * 3) }
            .getOrElse {
                SubsonicLibraryCache.ensureSongsLoaded()
                SubsonicLibraryCache.songsByGenre(genre, page * 3)
            }
        val window = (pool.size - page).coerceAtLeast(0)
        val off = if (window == 0) 0 else (LocalDate.now().toEpochDay() % (window + 1)).toInt()
        pool.drop(off).take(page).map { row -> SubsonicSongs.songOf(row, key, subsonic) }
    }

    // ── Library ─────────────────────────────────────────────────────────

    /**
     * The library page of the user's server: starred tracks in the liked
     * slot, playlists and artists on the shelves. Same shape as the YouTube
     * library page so the screen consumes either.
     */
    suspend fun library(): Result<LibraryPage> {
        val remote = libraryRemote().also { result ->
            // A silent failure here used to look like "the server has no
            // playlists" — the page fell back to its offline copy without a
            // word. Name it.
            result.onFailure { TrackLog.w(TAG, "library page failed: ${it.message}", it) }
        }
        if (remote.isSuccess) return remote
        // Offline: the page the cache can build.
        libraryCached()?.let { return Result.success(it) }
        return remote
    }

    /**
     * The library page as the cache can build it — the starred songs as the
     * liked list, the server's playlists, and the starred artists, which the
     * sync now keeps so the offline page keeps its Favorite artists shelf.
     * Null when nothing is synced.
     */
    /** The starred albums as a Library shelf — the remote and cached pages alike. */
    private fun favoriteAlbumsShelf(albums: List<SubsonicAlbum>, subsonic: SubsonicClient): HomeShelf? =
        albums.takeIf { it.isNotEmpty() }?.let { favourites ->
            HomeShelf(
                title = "Favorite albums",
                items = favourites.map { album ->
                    ShelfItem(
                        title = album.name,
                        subtitle = album.artist.takeIf { it.isNotBlank() } ?: "${album.songCount} songs",
                        thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it) },
                        videoId = null,
                        browseId = albumBrowseId(album.id),
                    )
                },
            )
        }

    /**
     * The playlists this device favorited, as a Library shelf. A local mark —
     * the Subsonic API accepts a star on a playlist and nothing reads it
     * back, so the only truth there is lives in AppSettings.
     */
    private fun favoritePlaylistsShelf(subsonic: SubsonicClient, playlists: List<SubsonicPlaylist>): HomeShelf? =
        AppSettings.favoritePlaylistIds.value
            .takeIf { it.isNotEmpty() }
            ?.let { ids -> playlists.filter { it.id in ids } }
            ?.takeIf { it.isNotEmpty() }
            ?.let { favourites ->
                HomeShelf(
                    title = "Favorite playlists",
                    items = favourites.map { playlist ->
                        playlistCard(playlist, subsonic)
                    },
                )
            }

    /** Every artist of the library — the remote and cached pages alike. */
    private fun artistsShelf(artists: List<SubsonicArtist>, subsonic: SubsonicClient): HomeShelf? =
        artists.takeIf { it.isNotEmpty() }?.let { rows ->
            HomeShelf(
                title = "Artists",
                items = rows.map { artist ->
                    ShelfItem(
                        title = artist.name,
                        subtitle = "${artist.albumCount} albums",
                        thumbnailUrl = artist.artistImageUrl
                            ?: artist.coverArt?.let { subsonic.coverArtUrl(it) },
                        videoId = null,
                        browseId = artistBrowseId(artist.id),
                    )
                },
            )
        }

    suspend fun libraryCached(): LibraryPage? = withContext(Dispatchers.Default) { libraryFromCache() }

    private suspend fun libraryFromCache(): LibraryPage? {
        SubsonicLibraryCache.ensureLoaded()
        if (!SubsonicLibraryCache.hasData()) return null
        val subsonic = client() ?: return null
        val key = serverKey(subsonic)
        val shelves = listOfNotNull(
            libraryPlaylistShelf(subsonic, SubsonicLibraryCache.cachedPlaylists().map { playlistCard(it, subsonic) }),
            SubsonicLibraryCache.cachedStarredArtists().takeIf { it.isNotEmpty() }?.let { favourites ->
                HomeShelf(
                    title = "Favorite artists",
                    items = favourites.map { artist ->
                        ShelfItem(
                            title = artist.name,
                            subtitle = "${artist.albumCount} albums",
                            thumbnailUrl = artist.artistImageUrl
                                ?: artist.coverArt?.let { subsonic.coverArtUrl(it) },
                            videoId = null,
                            browseId = artistBrowseId(artist.id),
                        )
                    },
                )
            },
            favoriteAlbumsShelf(SubsonicLibraryCache.cachedStarredAlbums(), subsonic),
            favoritePlaylistsShelf(subsonic, SubsonicLibraryCache.cachedPlaylists()),
            // The way into everything that is neither starred nor in a
            // playlist — the page offline is no use without it.
            artistsShelf(SubsonicLibraryCache.cachedArtists(), subsonic),
        )
        return LibraryPage(
            likedSongs = SubsonicLibraryCache.cachedStarred()
                .map { row -> SubsonicSongs.songOf(row, key, subsonic) },
            librarySongs = emptyList(),
            shelves = shelves,
        )
    }

    private suspend fun libraryRemote(): Result<LibraryPage> = runCatching {
        val subsonic = client()
            ?: return@runCatching LibraryPage(emptyList(), emptyList(), emptyList())
        val key = serverKey(subsonic)
        coroutineScope {
            // These are allowed to fail, and the page with them. They are
            // stored below, and a failure read as an empty list was written
            // over the real one: opening the Library without the server
            // erased every star the device knew of.
            val playlists = async<List<SubsonicPlaylist>> { subsonic.playlists() }
            val stars = async { readStarred(subsonic) }
            val artists = async<List<SubsonicArtist>> {
                runCatching { subsonic.artists().flatMap { it.artist } }
                    .getOrElse { SubsonicLibraryCache.cachedArtists() }
            }
            awaitAll(playlists, stars, artists)
            val starred = SubsonicLibraryCache.cachedStarred()
            val starredAlbums = stars.await().album
            val starredArtists = stars.await().artist
            // The starred lists the server just answered go to the cache too,
            // not only onto this page — the artist page's heart and the
            // notification's favorite button read the cache, and a star
            // toggled elsewhere (the server's own web UI among others) should
            // reach them at the next library fetch, not at the next full sync.
            // The songs are stored as they are read; see [refreshStarred].
            runCatching { SubsonicLibraryCache.storeStarredArtists(starredArtists) }
            runCatching { SubsonicLibraryCache.storeStarredAlbums(starredAlbums) }
            runCatching { SubsonicLibraryCache.storePlaylists(playlists.await()) }
            TrackLog.d(
                TAG,
                "library page: playlists=${playlists.await().size} starred=${starred.size} " +
                    "starredArtists=${starredArtists.size} artists=${artists.await().size}",
            )

            val shelves = buildList {
                libraryPlaylistShelf(subsonic, playlists.await().map { playlistCard(it, subsonic) })?.let(::add)
                starredArtists
                    .takeIf { it.isNotEmpty() }
                    ?.let { favourites ->
                        add(
                            HomeShelf(
                                title = "Favorite artists",
                                items = favourites.map { artist ->
                                    ShelfItem(
                                        title = artist.name,
                                        subtitle = "${artist.albumCount} albums",
                                        thumbnailUrl = artist.artistImageUrl
                                            ?: artist.coverArt?.let { subsonic.coverArtUrl(it) },
                                        videoId = null,
                                        browseId = artistBrowseId(artist.id),
                                    )
                                },
                            ),
                        )
                    }
                favoriteAlbumsShelf(starredAlbums, subsonic)?.let(::add)
                favoritePlaylistsShelf(subsonic, playlists.await())?.let(::add)
                artistsShelf(artists.await(), subsonic)?.let(::add)
            }
            LibraryPage(
                likedSongs = starred.map { row ->
                    SubsonicSongs.songOf(row, key, subsonic)
                },
                librarySongs = emptyList(),
                shelves = shelves,
            )
        }
    }

    // ── Recommendations (AudioMuse first) ─────────────────────────────────

    /** Whether a track plays with the server away: downloaded, or played whole before. */
    internal var isOnDevice: (String) -> Boolean = { id ->
        com.spacemusic.download.Downloads.verifiedSavedUri(id) != null || com.spacemusic.playback.AudioCache.hasWholeTrack(id)
    }

    /**
     * Radio seeded by one track of the library.
     *
     * AudioMuse, when configured, is the answer — its sonic analysis of
     * the user's own collection is the whole point of connecting it. The
     * server's own getSimilarSongs2 stands in when it isn't, and both name
     * tracks by this server's ids, so the queue needs no translation.
     *
     * Where there is an AudioMuse it names what there is to choose from, more
     * than is wanted, and what it named around the track before stands in while
     * it is away. The listener's taste and the AI on the device choose among
     * that; see [Listener]. The AI names them itself only where no AudioMuse
     * is set up, or when it has nothing to say of the track; then the server
     * does, then the artist and the genre.
     *
     * With [AppSettings.queueAi] off neither the taste nor the AI touches it:
     * AudioMuse's own answer, or the server's, in the order it came.
     *
     * With the server away only tracks this device holds a copy of are
     * named: the others would fail one after another.
     */
    suspend fun radio(seedTrackId: String, limit: Int = 30): List<Song> {
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        SubsonicLibraryCache.ensureSongsLoaded()
        val listener = Listener.of(key)
        val online = serverOnline.value
        fun songOf(id: String): Song? = SubsonicLibraryCache.songById(id)?.let { SubsonicSongs.songOf(it, key, subsonic) }
        suspend fun List<String>.playable(most: Int): List<String> = if (online) take(most) else withContext(Dispatchers.IO) {
            asSequence().filter { id -> songOf(id)?.let { isOnDevice(it.videoId) } == true }.take(most).toList()
        }

        val muse = audiomuse()
        val named = if (muse == null) emptyList() else {
            val answer = if (online) runCatching { muse.similarTracks(seedTrackId, limit = limit * RADIO_AMONG).map { it.itemId } }.getOrNull() else null
            answer?.takeIf { it.isNotEmpty() } ?: Suggestions.around(seedTrackId)
        }.minus(seedTrackId).playable(limit * RADIO_AMONG)
        val ai = AppSettings.queueAi.value
        suspend fun fit(ids: List<String>): Listener.Order =
            if (ai) withContext(Dispatchers.Default) { listener.order(ids, RADIO_SAY) } else Listener.Order(ids, emptySet())
        val fitted = fit(named)

        var chosen = fitted.chosen
        // Online AudioMuse's answer is enough however short; offline it is only what is left of one.
        val others = if (named.size >= limit || (online && named.isNotEmpty())) emptyList() else {
            val read = if (ai) withContext(Dispatchers.Default) { listener.readLike(seedTrackId) } else emptyList()
            val near = read
                .ifEmpty {
                    if (!online) return@ifEmpty emptyList()
                    runCatching { subsonic.similarSongs(seedTrackId, count = limit).map { it.id } }.getOrDefault(emptyList())
                }
                .ifEmpty { listener.kin(seedTrackId) }
            val pool = (near - seedTrackId - named.toSet()).playable(limit * RADIO_AMONG)
            fit(pool).ids.also { if (read.isNotEmpty()) chosen = chosen + it }
        }
        val ids = (fitted.ids + others).take(limit)
        TrackLog.d(TAG, "radio, ${if (online) "online" else "offline"}: ${named.size} from AudioMuse to choose from, ${others.size} others, ${ids.count { it in chosen }} of ${ids.size} an AI's doing")
        // Resolved in parallel — this was a getSong per track, one
        // after another, and the radio sat silent the whole way.
        return coroutineScope {
            ids.map { id -> async { songOf(id) ?: runCatching { AudioMuseTrack(itemId = id).rowAsSong(subsonic, key) }.getOrNull() } }
                .awaitAll().filterNotNull()
        }.markedIn(chosen)
    }

    /**
     * A plain-language playlist from AudioMuse's LLM pipeline — the
     * feature it exists for: "energetic hip hop for the gym" as a track
     * list of the user's own library.
     */
    suspend fun chatPlaylist(prompt: String, n: Int = 25): List<Song> {
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        val muse = audiomuse() ?: return emptyList()
        return runCatching {
            muse.chatPlaylist(prompt, n).queryResults.mapNotNull { track ->
                track.rowAsSong(subsonic, key)
            }
        }.getOrDefault(emptyList())
    }

    /**
     * The Song Path walk from one track to another — the ordered tracks of
     * the path, ready to queue. Empty when AudioMuse is off or the server
     * finds no path between the two within [steps].
     */
    suspend fun songPathSongs(startId: String, endId: String, steps: Int): List<Song> {
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        val muse = audiomuse() ?: return emptyList()
        return runCatching {
            muse.findPath(startId, endId, maxSteps = steps)
                .mapNotNull { track -> track.rowAsSong(subsonic, key) }
        }.getOrDefault(emptyList())
    }

    /**
     * The Sonic Fingerprint as queueable rows — the tracks closest to what
     * the media-server user plays most. Empty when AudioMuse is off.
     */
    suspend fun fingerprintSongs(n: Int): List<Song> {
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        val muse = audiomuse() ?: return emptyList()
        return runCatching {
            muse.sonicFingerprint(n).mapNotNull { track -> track.rowAsSong(subsonic, key) }
        }.getOrDefault(emptyList())
    }

    /** A prompt playlist as something to open: the browse id, and its title. */
    data class PromptPlaylist(val browseId: String, val title: String)

    /**
     * A prompt playlist, made and stored: AudioMuse's LLM pipeline answers,
     * every row is resolved against the library, and the whole playlist is
     * kept under a fresh id — so its page opens from the cache (the answer
     * is never the same twice, so re-asking would not re-open it) and its
     * header + can write it to the server. Fails, rather than answering an
     * empty playlist, when the pipeline comes back with nothing: a 200 with
     * zero tracks is a state the server has been seen in while green.
     */
    suspend fun generatePromptPlaylist(prompt: String, n: Int): Result<PromptPlaylist> {
        val subsonic = client()
            ?: return Result.failure(IllegalStateException("no library server"))
        val key = serverKey(subsonic)
        val muse = audiomuse()
            ?: return Result.failure(IllegalStateException("AudioMuse not configured"))
        return runCatching {
            val body = muse.chatPlaylist(prompt, n)
            val rows = coroutineScope {
                body.queryResults.map { track ->
                    async {
                        runCatching { subsonic.call("getSong.view", listOf("id" to track.itemId)).song }
                            .getOrNull()
                    }
                }.awaitAll().filterNotNull()
            }
            if (rows.isEmpty()) {
                throw IllegalStateException(
                    "the pipeline answered ${body.queryResults.size} rows, none of them playable",
                )
            }
            val title = promptPlaylistTitle(prompt)
            val id = UUID.randomUUID().toString()
            SubsonicLibraryCache.storeGeneratedPlaylist(
                SubsonicLibraryCache.GeneratedPlaylist(
                    id = id,
                    title = title,
                    createdAt = System.currentTimeMillis(),
                    songs = rows,
                ),
            )
            PromptPlaylist(browseId = SubsonicSongs.mixBrowseId(title, "aip:$id"), title = title)
        }
    }

    /**
     * A prompt as a playlist name: one line, pipe-free (the label rides
     * inside the browse id, whose separator it is), sixty characters.
     */
    private fun promptPlaylistTitle(prompt: String): String {
        val oneLine = prompt.replace(Regex("\\s+"), " ").replace('|', '/').trim()
        return if (oneLine.length <= 60) oneLine else oneLine.take(57) + "…"
    }

    /**
     * CLAP text search over the user's own library — AudioMuse's answers,
     * as queueable rows. Null when AudioMuse isn't configured, so the
     * caller knows the feature isn't there rather than that the search
     * came back empty.
     */
    suspend fun searchByText(query: String, limit: Int = 30): List<Song>? {
        val subsonic = client() ?: return null
        val key = serverKey(subsonic)
        val muse = audiomuse() ?: return null
        return runCatching {
            muse.searchByText(query, limit).mapNotNull { track -> track.rowAsSong(subsonic, key) }
        }.getOrDefault(emptyList())
    }

    /**
     * The moods Explore offers, as its buttons — the library's own mixes by
     * mood, each opening as a mix page. With AudioMuse, CLAP's reading of
     * each mood; without it, the mood's genre stand-in ([genreForMood]) —
     * a mood the library has no tag for drops out.
     */
    suspend fun audiomuseMoods(): List<MoodGenre>? {
        val subsonic = client() ?: return null
        val key = serverKey(subsonic)
        val muse = audiomuse()
        if (muse == null) {
            SubsonicLibraryCache.ensureLoaded()
            return LIBRARY_MOODS.mapNotNull { mood ->
                val genre = genreForMood(mood.name) ?: return@mapNotNull null
                val label = "${mood.name} Supermix"
                MoodGenre(
                    title = mood.name,
                    browseId = SubsonicSongs.mixBrowseId(label, "genre:$genre"),
                    params = null,
                    thumbnailUrl = SubsonicLibraryCache.songsByGenre(genre, 1).firstOrNull()
                        ?.coverArt?.let { subsonic.coverArtUrl(it) },
                )
            }
        }
        return runCatching {
            val day = LocalDate.now().toEpochDay()
            coroutineScope {
                LIBRARY_MOODS.mapIndexed { moodIndex, mood ->
                    async {
                        // The tile's mix turns with the day, like the Radio
                        // page's: same label, a different reading of it.
                        val variant = (moodIndex + day).mod(mood.queries.size)
                        val query = mood.queries[variant]
                        val spec = "clap:$query@$day"
                        val cover = muse.searchByText(query, limit = 1)
                            .firstOrNull()
                            ?.rowAsSong(subsonic, key)
                            ?.thumbnailUrl
                        MoodGenre(
                            title = mood.name,
                            browseId = SubsonicSongs.mixBrowseId("${mood.name} Supermix", spec),
                            params = null,
                            thumbnailUrl = cover,
                        )
                    }
                }.awaitAll()
            }
        }.getOrNull()
    }

    /**
     * The Explore page: the mood mixes, then the library's genres — each
     * a tile with the cover of one of its own songs, as the categories the
     * page has always shown carried a playlist's.
     */
    suspend fun explore(): Result<List<MoodGenreSection>> {
        val rows = runCatching {
            val subsonic = client() ?: return@runCatching emptyList()
            val key = serverKey(subsonic)
            coroutineScope {
                val moods = async { runCatching { audiomuseMoods() }.getOrNull().orEmpty() }
                val genres = async { moodsAndGenres().getOrDefault(emptyList()).flatMap { it.items } }
                awaitAll(moods, genres)
                val withCovers = genres.await().take(EXPLORE_GENRES).map { genre ->
                    async {
                        // The cache-first cover read shared with the home
                        // feed's genre tiles.
                        val cover = genreCover(subsonic, genre.title)
                        genre.copy(thumbnailUrl = cover)
                    }
                }.awaitAll()
                buildList {
                    moods.await().takeIf { it.isNotEmpty() }?.let { add(MoodGenreSection(title = "Moods", items = it)) }
                    if (withCovers.isNotEmpty()) add(MoodGenreSection(title = "Genres", items = withCovers))
                }
            }
        }
        // Built without the server it has no moods and the cache's genres: the
        // page as last built says more, and must not be replaced by this one.
        if (!serverOnline.value) return exploreCached()?.let { Result.success(it) } ?: rows
        val page = rows.getOrDefault(emptyList())
        // Today's page, kept for the tab to open from next time.
        if (page.isNotEmpty()) {
            SubsonicLibraryCache.storeExplorePage(
                SubsonicLibraryCache.ExplorePage(LocalDate.now().toEpochDay(), page),
            )
        }
        return rows
    }

    /** The Explore page as last built — today's, or the newest day kept. Null when nothing is stored. */
    suspend fun exploreCached(day: Long = LocalDate.now().toEpochDay()): List<MoodGenreSection>? {
        SubsonicLibraryCache.ensureLoaded()
        return SubsonicLibraryCache.explorePageOf(day)?.rows
            ?: SubsonicLibraryCache.latestExplorePage(day)?.rows
    }

    // ── Mixes ───────────────────────────────────────────────────────────

    /** A mood a mix can be asked for, as AudioMuse is asked for it. */
    private class LibraryMood(val name: String, val queries: List<String>)

    /** The moods, each with its flagship mix and the two behind it. */
    private val LIBRARY_MOODS = listOf(
        LibraryMood("Energy", listOf("high energy powerful songs", "energetic rock songs", "energetic driving songs")),
        LibraryMood("Relax", listOf("relaxed calm songs", "calm acoustic songs", "mellow soft songs")),
        LibraryMood("Feel Good", listOf("happy uplifting songs", "feel-good pop songs", "cheerful upbeat songs")),
        LibraryMood("Party", listOf("party danceable songs", "dance hits", "fun upbeat party songs")),
        LibraryMood("Feeling Blue", listOf("sad melancholic songs", "heartbreak sad songs", "lonely slow songs")),
        LibraryMood("Focus", listOf("calm instrumental focus music", "ambient relaxed music", "quiet peaceful music")),
    )

    /** Whether a browse id names a mix of this library's own making. */
    fun isLibraryMix(browseId: String): Boolean = SubsonicSongs.mixOf(browseId) != null

    /**
     * Whether it names a playlist the AI made — a day's generation, a Song
     * Path walk, a Sonic Fingerprint, a prompt playlist's stored answer, or one
     * of the [AutoPlaylists].
     * These are the pages whose header + may write them to the server as a
     * real playlist.
     */
    fun isAiMix(browseId: String): Boolean =
        SubsonicSongs.mixOf(browseId)?.second?.let { spec ->
            spec.startsWith("ai:") || spec.startsWith("path:") ||
                spec.startsWith("fp:") || spec.startsWith("aip:") || spec.startsWith("auto:")
        } == true

    /** The playlist's track ids on the server, however its spec names them. */
    private suspend fun aiMixTrackIds(browseId: String, spec: String): List<String>? = when {
        spec.startsWith("ai:") -> {
            // A day's generation: stored whole, its rows already are the
            // server's tracks.
            val parts = spec.removePrefix("ai:").split(':')
            val day = parts.getOrNull(0)?.toLongOrNull() ?: return null
            val index = parts.getOrNull(1)?.toIntOrNull() ?: return null
            SubsonicLibraryCache.aiPlaylistsOf(day)
                .firstOrNull { it.index == index }
                ?.songs
                ?.map { it.id }
        }

        spec.startsWith("aip:") ->
            // A prompt playlist: likewise stored whole, under its own id.
            SubsonicLibraryCache.generatedPlaylistOf(spec.removePrefix("aip:"))
                ?.songs
                ?.map { it.id }

        else ->
            // A path or fingerprint page holds a live answer; resolving it
            // again is one cheap AudioMuse read, and the ids ride the rows.
            mixSongs(browseId)
                .map { song -> SubsonicSongs.parsePackedId(song.videoId)?.second ?: song.videoId }
                .takeIf { it.isNotEmpty() }
    }

    /**
     * Writes an AI-made playlist into the listener's server, as a real
     * playlist under the name the page shows — the thing to do when a
     * generation was a keeper, since the shelf regenerates tomorrow and a
     * fingerprint or a prompt answer is never the same twice.
     */
    suspend fun saveAiPlaylistToServer(browseId: String): Boolean {
        val (label, spec) = SubsonicSongs.mixOf(browseId) ?: return false
        val subsonic = client() ?: return false
        val trackIds = aiMixTrackIds(browseId, spec) ?: return false
        return runCatching {
            subsonic.createPlaylist(label, trackIds) != null
        }.onFailure { TrackLog.w(TAG, "saving \"$label\" failed: ${it.message}") }
            .getOrDefault(false)
    }

    /** The moods Find Your Mood adds to [LIBRARY_MOODS], put in words the same way. */
    private val TILE_MOODS = listOf(
        LibraryMood("Workout", listOf("energetic workout songs", "intense gym training songs", "fast powerful motivational songs")),
        LibraryMood("Chill", listOf("chill laid-back songs", "mellow downtempo songs", "soft evening songs")),
        LibraryMood("Sleep", listOf("calm peaceful ambient songs", "soft slow lullaby songs", "gentle quiet piano songs")),
        LibraryMood("Love", listOf("romantic love songs", "tender love ballads", "sensual slow r&b love songs")),
        LibraryMood("Driving", listOf("upbeat driving songs", "road trip rock songs", "catchy energetic pop songs")),
        LibraryMood("Morning", listOf("happy morning songs", "bright acoustic pop songs", "warm optimistic songs")),
        LibraryMood("Gaming", listOf("energetic electronic songs", "intense electronic rock songs", "epic fast synth songs")),
        LibraryMood("Summer", listOf("happy summery songs", "tropical beach pop songs", "sunny reggae and pop songs")),
        LibraryMood("Outdoors", listOf("adventurous upbeat songs", "anthemic folk rock songs", "uplifting indie rock songs")),
        LibraryMood("Dinner", listOf("smooth jazzy songs", "soulful smooth songs", "bossa nova lounge songs")),
    )

    /** The mood each query is a wording of: mixes of one mood share what they played — see [mixFamily]. */
    private val MOOD_OF_QUERY = (LIBRARY_MOODS + TILE_MOODS)
        .flatMap { mood -> mood.queries.map { it to mood.name } }
        .toMap()

    /**
     * How AudioMuse is asked for a Find Your Mood station. Apple's moods
     * are its vocabulary — "Feeling Blue" is a mood, not a colour — so each
     * is put in the words a text search understands, in several wordings the
     * days take in turn.
     */
    private fun moodQueries(mood: TopPickMood): List<String> {
        val name = when (mood) {
            TopPickMood.ENERGY -> "Energy"
            TopPickMood.RELAX -> "Relax"
            TopPickMood.FEEL_GOOD -> "Feel Good"
            TopPickMood.PARTY, TopPickMood.SOCIAL, TopPickMood.WEEKEND -> "Party"
            TopPickMood.FEELING_BLUE, TopPickMood.HEARTBREAK -> "Feeling Blue"
            TopPickMood.FOCUS, TopPickMood.WORK -> "Focus"
            TopPickMood.FITNESS, TopPickMood.SPORTS, TopPickMood.MOTIVATION -> "Workout"
            TopPickMood.CHILL, TopPickMood.ALONE_TIME, TopPickMood.HOME, TopPickMood.EVENING -> "Chill"
            TopPickMood.SLEEP, TopPickMood.WELLBEING -> "Sleep"
            TopPickMood.LOVE -> "Love"
            TopPickMood.COMMUTING -> "Driving"
            TopPickMood.MORNING -> "Morning"
            TopPickMood.GAMING -> "Gaming"
            TopPickMood.SUMMERTIME, TopPickMood.HOLIDAY -> "Summer"
            TopPickMood.OUTDOORS -> "Outdoors"
            TopPickMood.AFTER_HOURS, TopPickMood.EATING_COOKING -> "Dinner"
        }
        return (LIBRARY_MOODS + TILE_MOODS).first { it.name == name }.queries
    }

    /** The mood a Mood for You card carries, by the hour — as Apple Music's does. */
    fun moodForHour(hour: Int): TopPickMood = when (hour) {
        in 6..11 -> TopPickMood.MORNING
        in 12..16 -> TopPickMood.FEEL_GOOD
        in 17..20 -> TopPickMood.ENERGY
        else -> TopPickMood.RELAX
    }

    /**
     * The genre stand-ins for the library's moods, best first — the server's
     * own tags answering for a mood when no AudioMuse is connected to mean
     * it. A mood whose tags the library has none of simply is not drawn.
     */
    private val MOOD_GENRES = mapOf(
        "Energy" to listOf("Rock", "Metal", "Alternative", "Punk", "Hard Rock"),
        "Relax" to listOf("Chill", "Acoustic", "Jazz", "Ambient", "Lounge", "Easy Listening"),
        "Feel Good" to listOf("Pop", "Soul", "Funk", "Reggae", "R&B"),
        "Party" to listOf("Dance", "Disco", "Electro", "House", "EDM", "Techno"),
        "Feeling Blue" to listOf("Blues", "Indie", "Sad", "Singer/Songwriter", "Country"),
        "Focus" to listOf("Ambient", "Classical", "Instrumental", "New Age", "Soundtrack"),
    )

    /** The first of a mood's genre stand-ins the library actually has, or none. */
    private fun genreForMood(moodName: String): String? {
        val candidates = MOOD_GENRES[moodName].orEmpty()
        val known = SubsonicLibraryCache.cachedGenres()
        return candidates.firstOrNull { candidate -> known.any { it.equals(candidate, ignoreCase = true) } }
            ?: known.firstOrNull { genre -> candidates.any { genre.contains(it, ignoreCase = true) } }
    }

    /** The library mood a TopPickMood tile falls under — the same six the moods carry. */
    private fun moodGenreName(mood: TopPickMood): String = when (mood) {
        TopPickMood.ENERGY -> "Energy"
        TopPickMood.RELAX, TopPickMood.CHILL, TopPickMood.ALONE_TIME, TopPickMood.HOME,
        TopPickMood.EVENING, TopPickMood.SLEEP, TopPickMood.WELLBEING -> "Relax"
        TopPickMood.FEEL_GOOD, TopPickMood.MORNING, TopPickMood.SUMMERTIME,
        TopPickMood.HOLIDAY, TopPickMood.LOVE -> "Feel Good"
        TopPickMood.PARTY, TopPickMood.SOCIAL, TopPickMood.WEEKEND -> "Party"
        TopPickMood.FEELING_BLUE, TopPickMood.HEARTBREAK -> "Feeling Blue"
        TopPickMood.FOCUS, TopPickMood.WORK -> "Focus"
        TopPickMood.FITNESS, TopPickMood.SPORTS, TopPickMood.MOTIVATION,
        TopPickMood.GAMING, TopPickMood.OUTDOORS, TopPickMood.COMMUTING -> "Energy"
        TopPickMood.AFTER_HOURS, TopPickMood.EATING_COOKING -> "Relax"
    }

    /**
     * The spec behind a mood's mix. With AudioMuse, CLAP's text search of the
     * listener's tracks; without it, the mood's genre stand-in — approximate,
     * but the library's own tags answering. Null when neither can say it:
     * no AudioMuse and no matching genre, and a mood nothing can fill is
     * not drawn at all.
     */
    fun moodSpec(mood: TopPickMood, seed: Long): String? {
        if (audiomuse() != null) {
            val queries = moodQueries(mood)
            // The ordinal rides along so that two tiles sharing a wording —
            // Party and Social — are still two mixes.
            return "clap:${queries[(mood.ordinal + seed).mod(queries.size)]}@$seed.${mood.ordinal}"
        }
        val genre = genreForMood(moodGenreName(mood)) ?: return null
        return "genre:$genre"
    }

    /**
     * What a mix shares with the ones that would repeat it: every wording of
     * a mood, one artist's stations, the blends of several artists. Null for
     * the mixes AudioMuse doesn't cast.
     */
    private fun mixFamily(spec: String): String? = when {
        spec.startsWith("clap:") ->
            spec.removePrefix("clap:").substringBeforeLast('@').let { query -> "mood:${MOOD_OF_QUERY[query] ?: query}" }
        spec.startsWith("artists:") -> "artists"
        spec.startsWith("artist:") -> "artist:" + spec.removePrefix("artist:").substringBefore(':')
        else -> null
    }

    /**
     * The tracks behind a mix, in the order the mix was asked for.
     *
     * A mix names its tracks by a spec rather than holding them. The cards
     * Home shows are resolved ahead of the tap (see [prepareMixes]); any other
     * is fetched here. Empty for anything that isn't a mix or when neither the
     * server nor the cache can fill it.
     */
    suspend fun mixSongs(browseId: String): List<Song> {
        val (label, spec) = SubsonicSongs.mixOf(browseId) ?: return emptyList()
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        val started = System.nanoTime()
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        val day = LocalDate.now().toEpochDay()
        // The answer this spec gave today stands in for the read.
        val stored = answerOfToday(spec, day)
        val songs = stored?.songs?.map { row -> SubsonicSongs.songOf(row, key, subsonic) }?.markedIn(stored.chosen)
            ?: resolveMix(spec, subsonic, key)
        val family = mixFamily(spec)
        if (songs.isNotEmpty()) {
            if (family != null) {
                SubsonicLibraryCache.noteServedMix(MixRotation.Served(spec, family, day, songs.map(::trackIdOf)))
            }
            val source = if (stored != null) "stored" else "live"
            TrackLog.d(TAG, "mix \"$label\": ${songs.size} songs, $source, ${(System.nanoTime() - started) / 1_000_000} ms")
            return songs
        }
        // Nothing could answer it now. The last answer it had, or that its
        // mood or artist had on another day, or for a mood that was never
        // opened, the genre that stands in for it.
        val rows = (
            SubsonicLibraryCache.latestMixAnswer(spec)
                ?: family?.let { SubsonicLibraryCache.latestMixAnswer { other -> mixFamily(other) == it } }
            )?.songs
            ?: genreForMood(
                family?.removePrefix("mood:")?.takeIf { it in MOOD_GENRES }
                    ?: label.substringBefore(" Supermix").substringBefore(" Mix"),
            )
                ?.takeIf { spec.startsWith("clap:") }
                ?.let { SubsonicLibraryCache.songsByGenre(it, MIX_ROWS) }
            ?: emptyList()
        return rows.map { row -> SubsonicSongs.songOf(row, key, subsonic) }
    }

    /**
     * What [spec] gave today. A mix AudioMuse cast before the listener switched
     * the AI there on or off is cast again, while AudioMuse can be asked.
     */
    private suspend fun answerOfToday(spec: String, day: Long): SubsonicLibraryCache.MixAnswer? =
        SubsonicLibraryCache.mixAnswerOf(spec, day)?.takeIf { answer ->
            answer.ai == AppSettings.aiIn(AiPlace.MOODS) || mixFamily(spec) == null ||
                !serverOnline.value || audiomuse() == null
        }

    /** The mixes being resolved right now, so a tap joins the preparation it overtook. */
    private val resolvingMixes = java.util.concurrent.ConcurrentHashMap<String, Deferred<List<Song>>>()

    /** Resolves [spec] live and keeps its answer for the day. Empty when nothing answers. */
    private suspend fun resolveMix(spec: String, subsonic: SubsonicClient, key: String): List<Song> {
        val slot = "$key|$spec"
        val mine = aiScope.async(start = CoroutineStart.LAZY) {
            try {
                // One that finished between the caller's look and this one.
                answerOfToday(spec, LocalDate.now().toEpochDay())
                    ?.let { answer -> return@async answer.songs.map { SubsonicSongs.songOf(it, key, subsonic) }.markedIn(answer.chosen) }
                val standIn = AtomicBoolean(false)
                val songs = runCatching { mixSongs(spec, subsonic, key, standIn) }
                    .onFailure { TrackLog.w(TAG, "mix $spec failed", it) }
                    .getOrDefault(emptyList())
                // Only a live answer is the day's: a stand-in would otherwise
                // hold the mix until midnight with the servers back.
                if (songs.isNotEmpty() && serverOnline.value && !standIn.get()) storeMixAnswer(spec, songs, subsonic)
                songs
            } finally {
                resolvingMixes.remove(slot)
            }
        }
        val running = resolvingMixes.putIfAbsent(slot, mine)
        if (running == null) return mine.await()
        mine.cancel()
        return running.await()
    }

    private val preparingMixes = Mutex()

    /**
     * Resolves the AudioMuse mixes among [browseIds] ahead of the tap, so the
     * tap only reads the cache. One at a time: AudioMuse is a home server, and
     * two mixes of one mood must see each other to differ. Costs nothing for
     * the ones today already has, and gives up at the first AudioMuse leaves
     * unanswered — the tap asks again.
     */
    suspend fun prepareMixes(browseIds: List<String>) = preparingMixes.withLock {
        if (audiomuse() == null || !serverOnline.value) return@withLock
        val subsonic = client() ?: return@withLock
        val key = serverKey(subsonic)
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        val day = LocalDate.now().toEpochDay()
        for (spec in browseIds.mapNotNull { SubsonicSongs.mixOf(it)?.second }.distinct()) {
            if (mixFamily(spec) == null || answerOfToday(spec, day) != null) continue
            resolveMix(spec, subsonic, key)
            if (answerOfToday(spec, day) == null) return@withLock
        }
    }

    /** Today's mixes behind the Find Your Mood tiles Home shows, for [prepareMixes]. */
    fun findYourMoodMixes(): List<String> = TopPickMood.entries.filter { it.isCoreMood }
        .mapNotNull { mood -> moodSpec(mood, LocalDate.now().toEpochDay()) }
        .map { spec -> SubsonicSongs.mixBrowseId("Mood", spec) }

    private fun trackIdOf(song: Song): String =
        SubsonicSongs.parsePackedId(song.videoId)?.second ?: song.videoId

    /**
     * Keeps a mix's resolved answer for the rest of the day. The rows are
     * the library's own — read from the sync's copy, a getSong only for a
     * track it somehow lacks — and the day's `ai:`/`aip:` playlists are
     * already stored whole, so they are not doubled here.
     */
    private suspend fun storeMixAnswer(spec: String, songs: List<Song>, subsonic: SubsonicClient) {
        if (spec.startsWith("ai:") || spec.startsWith("aip:") || spec.startsWith("daily:") || spec.startsWith("auto:") || spec == "unheard") return
        val rows = songs.map { song ->
            val trackId = trackIdOf(song)
            SubsonicLibraryCache.songById(trackId)
                ?: runCatching { subsonic.call("getSong.view", listOf("id" to trackId)).song }.getOrNull()
        }.filterNotNull()
        if (rows.isNotEmpty()) {
            SubsonicLibraryCache.storeMixAnswer(
                SubsonicLibraryCache.MixAnswer(
                    spec = spec,
                    day = LocalDate.now().toEpochDay(),
                    songs = rows,
                    chosen = songs.filter { it.byAi }.map(::trackIdOf),
                    ai = AppSettings.aiIn(AiPlace.MOODS),
                ),
            )
        }
    }

    /** The live read behind [resolveMix]. Sets [standIn] when AudioMuse was asked and something else answered. */
    private suspend fun mixSongs(
        spec: String,
        subsonic: SubsonicClient,
        key: String,
        standIn: AtomicBoolean,
    ): List<Song> {
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        return coroutineScope {
            val row: (SubsonicSong) -> Song = { SubsonicSongs.songOf(it, key, subsonic) }
            // AudioMuse names tracks by id only, so each is looked up; in
            // parallel, since a mix is asked for as a queue to play now.
            suspend fun muse(block: suspend AudioMuseClient.() -> List<AudioMuseTrack>): List<Song> {
                val client = audiomuse() ?: return emptyList()
                val tracks = runCatching { client.block() }.getOrDefault(emptyList())
                val songs = tracks
                    .map { track -> async { runCatching { track.rowAsSong(subsonic, key) }.getOrNull() } }
                    .awaitAll()
                    .filterNotNull()
                return songs
            }
            // The day's cast out of a pool deeper than the mix is long — see
            // [MixRotation]. Only the tracks it takes are looked up.
            suspend fun cast(block: suspend AudioMuseClient.() -> List<AudioMuseTrack>): List<Song> {
                val client = audiomuse(readTimeoutSec = MIX_TIMEOUT_SEC) ?: return emptyList()
                val pool = runCatching { client.block() }
                    .onFailure { TrackLog.w(TAG, "mix $spec: AudioMuse gave no answer: ${it.message}") }
                    .getOrDefault(emptyList())
                    .associateBy { it.itemId }
                val family = mixFamily(spec) ?: spec
                val today = LocalDate.now().toEpochDay()
                // Its siblings of today sit out too, opened or not: they are
                // on the same screen.
                val siblings = SubsonicLibraryCache.mixAnswersOf(today)
                    .filter { it.spec != spec && mixFamily(it.spec) == family }
                    .map { answer -> MixRotation.Served(answer.spec, family, today, answer.songs.map { it.id }) }
                // What fits the mood or the artist, and of that what fits the
                // listener: one likes their energetic songs loud, another fast.
                val fitted = Listener.of(key).order(pool.keys.toList(), ai = AppSettings.aiIn(AiPlace.MOODS))
                val order = MixRotation.order(
                    pool = fitted.ids,
                    lastServed = MixRotation.lastServed(SubsonicLibraryCache.servedMixes() + siblings, family),
                    played = SubsonicRecents.ids(key).mapNotNullTo(HashSet()) { SubsonicSongs.parsePackedId(it)?.second },
                    today = today,
                    random = Random("$spec#$today".hashCode()),
                )
                val songs = mutableListOf<Song>()
                // Again only for the places of tracks the library no longer holds.
                for (batch in order.chunked(MIX_ROWS).take(2)) {
                    songs += batch
                        .map { id -> async { pool.getValue(id).rowAsSong(subsonic, key) } }
                        .awaitAll()
                        .filterNotNull()
                    if (songs.size >= MIX_ROWS) break
                }
                return songs.take(MIX_ROWS).markedIn(fitted.chosen)
            }
            fun standingIn() { if (audiomuse() != null) standIn.set(true) }
            val artistId = spec.substringAfter("artist:", "").substringBefore(':')
            val artistName = spec.substringAfter("artist:", "").substringAfter(':', "")
            suspend fun songsOfThisArtist(): List<Song> = runCatching {
                subsonic.search(artistName, songCount = 200, artistCount = 0, albumCount = 0).song
                    .filter { it.artistId == artistId }
                    .map(row)
            }.getOrDefault(emptyList())
            when {
                spec.startsWith("ai:") -> {
                    // "ai:<day>:<index>": the stored tracks of that day's
                    // generated playlist — the page costs no network and the
                    // day's generation once.
                    val (day, index) = spec.removePrefix("ai:").split(':')
                        .map { it.toLongOrNull() ?: 0L }
                    SubsonicLibraryCache.aiPlaylistsOf(day)
                        .firstOrNull { it.index == index.toInt() }
                        ?.songs
                        .orEmpty()
                        .map(row)
                }

                // "daily:<day>:<index>": one of the day's mixes, and "unheard":
                // the station of what the listener never played. Both were
                // worked out for Home and are only read here.
                spec.startsWith("daily:") -> {
                    val (day, index) = spec.removePrefix("daily:").split(':').map { it.toLongOrNull() ?: 0L }
                    Suggestions.mixOf(key, day, index.toInt()).mapNotNull(SubsonicLibraryCache::songById).map(row)
                        .markedIn(Suggestions.chosenOf(key, day, index.toInt()))
                }

                spec.startsWith("auto:") -> AutoPlaylists.idsOf(key, spec).mapNotNull(SubsonicLibraryCache::songById).map(row)
                    .markedIn(AutoPlaylists.chosenOf(key, spec))

                spec == "unheard" -> Suggestions.latest(key).let { set ->
                    set?.unheard.orEmpty().mapNotNull(SubsonicLibraryCache::songById).map(row).markedIn(set?.chosen)
                }

                spec.startsWith("path:") -> {
                    // "path:<start>:<end>:<steps>": the Song Path walk from
                    // one track to another, in the order the path takes —
                    // a live read, since the server answers it in moments.
                    val parts = spec.removePrefix("path:").split(':')
                    val start = parts.getOrNull(0).orEmpty()
                    val end = parts.getOrNull(1).orEmpty()
                    val steps = parts.getOrNull(2)?.toIntOrNull() ?: PATH_DEFAULT_STEPS
                    muse { findPath(start, end, maxSteps = steps) }
                }

                spec.startsWith("fp:") ->
                    // "fp:<n>": the Sonic Fingerprint — the tracks closest
                    // to the centroid of what the media-server user plays
                    // most. The server holds the credentials; nothing to
                    // pass but the size.
                    muse { sonicFingerprint(spec.removePrefix("fp:").toIntOrNull() ?: 50) }

                spec.startsWith("aip:") -> {
                    // "aip:<id>": a prompt playlist's stored answer — the
                    // generation is minutes-slow and never the same twice,
                    // so the page reads the cache and costs no network.
                    SubsonicLibraryCache.generatedPlaylistOf(spec.removePrefix("aip:"))
                        ?.songs
                        .orEmpty()
                        .map(row)
                }

                spec.startsWith("clap:") ->
                    // "clap:<query>@<n>": the number tells one day's mix, and
                    // one tile's, from another's; the search is the same.
                    cast { searchByText(spec.removePrefix("clap:").substringBeforeLast('@'), limit = MIX_POOL) }

                spec.startsWith("artists:") -> {
                    val ids = spec.removePrefix("artists:").split(',').filter { it.isNotBlank() }
                    when {
                        ids.isEmpty() -> starredListed(subsonic).map(row)
                        // No AudioMuse, or none that answers: the artists'
                        // own most played stand in, as the cache holds them.
                        else -> cast { alchemy(addArtistIds = ids, n = MIX_POOL) }.ifEmpty {
                            standingIn()
                            SubsonicLibraryCache.cachedSongs()
                                .filter { it.artistId in ids }
                                .sortedByDescending { it.playCount ?: 0L }
                                .shuffled()
                                .take(MIX_ROWS)
                                .map(row)
                        }
                    }
                }

                spec.startsWith("artist:") ->
                    cast { alchemy(addArtistIds = listOf(artistId), n = MIX_POOL) }
                        // With no AudioMuse the artist's own catalogue is the mix;
                        // offline, the copy of it the cache holds.
                        .ifEmpty {
                            standingIn()
                            songsOfThisArtist().shuffled().take(MIX_ROWS)
                        }
                        .ifEmpty {
                            SubsonicLibraryCache.cachedSongs()
                                .filter { it.artistId == artistId }
                                .shuffled()
                                .take(MIX_ROWS)
                                .map(row)
                        }

                spec == "starred" -> runCatching { refreshStarred(subsonic).map(row) }
                    .getOrDefault(emptyList())
                    .ifEmpty { SubsonicLibraryCache.cachedStarred().map(row) }

                spec.startsWith("liked:") ->
                    // An artist page's Liked songs: this account's starred
                    // tracks by that artist, in the starred list's own order —
                    // newest first — read whole from the cache, exact and
                    // offline.
                    SubsonicLibraryCache.cachedStarred()
                        .filter { it.artistId == spec.removePrefix("liked:") }
                        .map(row)

                spec.startsWith("albums:") -> {
                    val type = spec.removePrefix("albums:")
                    val albums = runCatching { subsonic.albums(type = type, size = ALBUMS_PER_MIX) }
                        .getOrDefault(emptyList())
                        .ifEmpty { SubsonicLibraryCache.albumsAsListed(type, ALBUMS_PER_MIX) }
                    albums.map { album ->
                        async { songsOfListedAlbum(subsonic, album.id) }
                    }.awaitAll().flatten().map(row).take(MIX_ROWS)
                }

                spec.startsWith("year:") -> {
                    val (from, to) = spec.removePrefix("year:").split(':').map { it.toIntOrNull() ?: 0 }
                    val albums = runCatching { subsonic.albumsByYear(from, to, size = ALBUMS_PER_MIX) }
                        .getOrDefault(emptyList())
                        .ifEmpty { SubsonicLibraryCache.albumsByYear(from, to, ALBUMS_PER_MIX) }
                    albums.map { album ->
                        async { songsOfListedAlbum(subsonic, album.id) }
                    }.awaitAll().flatten().map(row).take(MIX_ROWS)
                }

                spec.startsWith("genre:") ->
                    runCatching { subsonic.songsByGenre(spec.removePrefix("genre:"), count = 120).map(row) }
                        .getOrDefault(emptyList())
                        .ifEmpty { SubsonicLibraryCache.songsByGenre(spec.removePrefix("genre:"), 120).map(row) }
                        .shuffled()
                        .take(MIX_ROWS)

                spec == "random" -> runCatching { subsonic.randomSongs(MIX_ROWS).map(row) }
                    .getOrDefault(emptyList())
                    .ifEmpty { SubsonicLibraryCache.randomSongs(MIX_ROWS).map(row) }

                else -> emptyList()
            }
        }
    }

    /**
     * The mixes the Radio page is made of, as the app's own mix rows.
     *
     * Its tiles are named as they always were — My Supermix, the Discover and
     * Replay mixes, Liked Music — so the page groups them exactly as it does
     * YouTube's; only what fills them is different. Every one is the
     * listener's own library: what they play most, what they added lately,
     * what they starred, the artists they return to, and — where AudioMuse is
     * connected — what their tracks sound like, blended by artist and asked
     * for by mood.
     */
    /** The albums a list endpoint returns, or the cache's copy when it answers nothing. */
    private suspend fun listedAlbums(subsonic: SubsonicClient, type: String, size: Int): List<SubsonicAlbum> =
        runCatching { subsonic.albums(type = type, size = size) }
            .getOrDefault(emptyList())
            .ifEmpty {
                SubsonicLibraryCache.ensureLoaded()
                SubsonicLibraryCache.albumsAsListed(type, size)
            }

    /** One album's tracks, or the cache's copy when the server doesn't answer. */
    private suspend fun songsOfListedAlbum(subsonic: SubsonicClient, albumId: String): List<SubsonicSong> =
        runCatching { subsonic.album(albumId)?.song.orEmpty() }.getOrDefault(emptyList())
            .ifEmpty {
                SubsonicLibraryCache.ensureSongsLoaded()
                SubsonicLibraryCache.songsOfAlbum(albumId)
            }

    /**
     * The server's playlists, or the cache's copy when it can't be asked. An
     * empty answer stands: having no playlists is a thing a server can say.
     */
    private suspend fun listedPlaylists(subsonic: SubsonicClient): List<SubsonicPlaylist> =
        runCatching { subsonic.playlists() }.getOrElse {
            SubsonicLibraryCache.ensureLoaded()
            SubsonicLibraryCache.cachedPlaylists()
        }

    private suspend fun starredListed(subsonic: SubsonicClient): List<SubsonicSong> =
        runCatching { refreshStarred(subsonic) }.getOrDefault(emptyList())
            .ifEmpty { SubsonicLibraryCache.cachedStarred() }

    private suspend fun randomListed(subsonic: SubsonicClient, size: Int): List<SubsonicSong> =
        runCatching { subsonic.randomSongs(size) }.getOrDefault(emptyList())
            .ifEmpty { SubsonicLibraryCache.randomSongs(size) }

    private suspend fun byYearListed(subsonic: SubsonicClient, from: Int, to: Int, size: Int): List<SubsonicAlbum> =
        runCatching { subsonic.albumsByYear(from, to, size) }.getOrDefault(emptyList())
            .ifEmpty { SubsonicLibraryCache.albumsByYear(from, to, size) }

    suspend fun mixes(seed: Long = LocalDate.now().toEpochDay()): List<KeyedMix> {
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        val rows = runCatching {
            coroutineScope {
                suspend fun <T> read(block: suspend () -> List<T>): List<T> =
                    runCatching { block() }.getOrDefault(emptyList())

                val recent = async { listedAlbums(subsonic, "recent", 30) }
                val frequent = async { listedAlbums(subsonic, "frequent", 30) }
                val newest = async { listedAlbums(subsonic, "newest", 10) }
                val archive = async { byYearListed(subsonic, 1900, 2015, 1) }
                val random = async { randomListed(subsonic, 1) }
                val starred = async { starredListed(subsonic) }
                val moods = async {
                    if (audiomuse() != null) moodMixCards(subsonic, key, seed) else emptyList()
                }
                awaitAll(recent, frequent, newest, archive, random, starred, moods)

                val artists = (recent.await() + frequent.await())
                    .filter { it.artistId != null && it.artist.isNotBlank() && isAnArtist(it.artist) }
                    .distinctBy { it.artistId }
                    .take(ARTIST_MIXES)
                fun cover(album: SubsonicAlbum?): String? =
                    album?.coverArt?.let { subsonic.coverArtUrl(it) }
                fun songCover(song: SubsonicSong?): String? =
                    song?.coverArt?.let { subsonic.coverArtUrl(it) }
                fun mix(
                    title: String,
                    subtitle: String,
                    thumbnail: String?,
                    label: String,
                    spec: String,
                ) = KeyedMix(
                    ShelfItem(
                        title = title,
                        subtitle = subtitle,
                        thumbnailUrl = thumbnail,
                        videoId = null,
                        browseId = SubsonicSongs.mixBrowseId(label, spec),
                    ),
                    label,
                )
                val supermix = supermixSpec(artists)

                buildList {
                    add(mix("My Supermix", if (audiomuse() != null) "Your artists, blended by AudioMuse" else "Your artists, most played", cover(artists.firstOrNull()), "My Supermix", supermix))
                    add(mix("Discover Mix", "The rest of your library", songCover(random.await().firstOrNull()), "Discover Mix", "random"))
                    add(mix("New Release Mix", "Added to your library lately", cover(newest.await().firstOrNull()), "New Release Mix", "albums:newest"))
                    add(mix("Replay Mix", "What you have been playing", cover(recent.await().firstOrNull()), "Replay Mix", "albums:recent"))
                    add(mix("Archive Mix", "The older corners of your library", cover(archive.await().firstOrNull()), "Archive Mix", "year:1900:2015"))
                    add(mix("Liked Music", "Your starred songs", songCover(starred.await().firstOrNull()), "Liked Music", "starred"))
                    artists.forEach { album ->
                        val name = album.artist
                        add(
                            mix(
                                "$name Mix", "Mix",
                                cover((recent.await() + frequent.await()).firstOrNull { it.artistId == album.artistId }),
                                "$name Mix",
                                "artist:${album.artistId}:$name",
                            ),
                        )
                    }
                    addAll(moods.await())
                }
            }
        }.getOrDefault(emptyList())
        // As with Explore: the last page built with the server stands.
        if (!serverOnline.value) return mixesCached() ?: rows
        // The page as built today, for the tab to open from next time —
        // the snapshot that keeps a rebuilt tab off the skeleton.
        if (rows.isNotEmpty()) {
            SubsonicLibraryCache.storeMixesPage(
                SubsonicLibraryCache.MixesPage(LocalDate.now().toEpochDay(), rows),
            )
        }
        return rows
    }

    /** The Radio page as last built — today's, or the newest day kept. Null when nothing is stored. */
    suspend fun mixesCached(day: Long = LocalDate.now().toEpochDay()): List<KeyedMix>? {
        SubsonicLibraryCache.ensureLoaded()
        return SubsonicLibraryCache.mixesPageOf(day)?.rows
            ?: SubsonicLibraryCache.latestMixesPage(day)?.rows
    }

    /**
     * The mood mixes, three per mood: its flagship and the two behind it.
     * Named as the Radio page already reads them ("<Mood> Supermix",
     * "<Mood> Mix 1"), so they land in a row of their own under their mood.
     *
     * Without AudioMuse there is one card per mood — its genre stand-in,
     * one mix per mood is what a genre fairly supports — and no card at
     * all for a mood the library has no tag for.
     */
    private suspend fun moodMixCards(subsonic: SubsonicClient, key: String, seed: Long = 0): List<KeyedMix> =
        runCatching {
            coroutineScope {
                val muse = audiomuse()
                if (muse == null) {
                    SubsonicLibraryCache.ensureLoaded()
                    LIBRARY_MOODS.mapNotNull { mood ->
                        val genre = genreForMood(mood.name) ?: return@mapNotNull null
                        val label = "${mood.name} Supermix"
                        KeyedMix(
                            ShelfItem(
                                title = label,
                                subtitle = genre,
                                thumbnailUrl = SubsonicLibraryCache.songsByGenre(genre, 1).firstOrNull()
                                    ?.coverArt?.let { subsonic.coverArtUrl(it) },
                                videoId = null,
                                browseId = SubsonicSongs.mixBrowseId(label, "genre:$genre"),
                            ),
                            label,
                        )
                    }
                } else {
                    LIBRARY_MOODS.flatMapIndexed { moodIndex, mood ->
                        mood.queries.mapIndexed { index, _ ->
                            async {
                                val label = if (index == 0) "${mood.name} Supermix" else "${mood.name} Mix $index"
                                // The variant each card reads rotates with [seed]
                                // — a pull turns the shelf without renaming it —
                                // and the rotation rides the spec, so the mix
                                // page turns the same way when it is opened.
                                val variant = (moodIndex + index + seed).mod(mood.queries.size)
                                val query = mood.queries[variant]
                                val spec = "clap:$query@$seed"
                                val cover = muse
                                    .searchByText(query, limit = 1)
                                    ?.firstOrNull()
                                    ?.rowAsSong(subsonic, key)
                                    ?.thumbnailUrl
                                ShelfItem(
                                    title = label,
                                    subtitle = "AudioMuse",
                                    thumbnailUrl = cover,
                                    videoId = null,
                                    browseId = SubsonicSongs.mixBrowseId(label, spec),
                                ) to label
                            }
                        }
                    }.awaitAll().map { KeyedMix(it.first, it.second) }
                }
            }
        }.getOrDefault(emptyList())

    /**
     * The Top Picks row, as the library can fill it: its newest additions,
     * stations built on the artists played most, and the mixes behind the
     * Radio page's tiles. A release opens its page; everything else starts
     * a station of the library's own tracks — see [mixSongs].
     */
    suspend fun topPicks(seed: Long = 0): List<TopPick> = withContext(Dispatchers.Default) { drawTopPicks(seed) }

    private suspend fun drawTopPicks(seed: Long): List<TopPick> {
        val subsonic = client() ?: return emptyList()
        return runCatching {
            coroutineScope {
                suspend fun <T> read(block: suspend () -> List<T>): List<T> =
                    runCatching { block() }.getOrDefault(emptyList())

                val newest = async { listedAlbums(subsonic, "newest", 30) }
                val recent = async { listedAlbums(subsonic, "recent", 20) }
                val frequent = async { listedAlbums(subsonic, "frequent", 20) }
                val starred = async { starredListed(subsonic) }
                val thisYear = LocalDate.now().year
                val releasedThisYear = async { byYearListed(subsonic, thisYear, thisYear, 20) }
                awaitAll(newest, recent, frequent, starred, releasedThisYear)

                val added = newest.await()
                val played = recent.await() + frequent.await()
                val roll = java.util.Random(seed)
                val artists = played
                    .filter { it.artistId != null && isAnArtist(it.artist) }
                    .distinctBy { it.artistId }
                    .shuffled(roll)
                fun covers(albums: List<SubsonicAlbum>): List<String> =
                    albums.mapNotNull { it.coverArt?.let(subsonic::coverArtUrl) }.distinct()
                fun mix(label: String, spec: String) = SubsonicSongs.mixBrowseId(label, spec)
                fun mixCard(title: String, subtitle: String, label: String, spec: String, images: List<String>) =
                    TopPick(
                        kind = TopPickKind.NEW_RELEASE_MIX,
                        title = title,
                        subtitle = subtitle,
                        images = images,
                        browseId = mix(label, spec),
                    )
                fun station(kind: TopPickKind, label: String, spec: String) =
                    TopPick(kind = kind, browseId = mix(label, spec))
                fun artistStation(album: SubsonicAlbum): TopPick {
                    val name = album.artist
                    return TopPick(
                        kind = TopPickKind.ARTIST_AND_SIMILAR,
                        artistName = name,
                        images = covers(played.filter { it.artistId == album.artistId }).take(3),
                        browseId = mix("$name & Similar", "artist:${album.artistId}:$name"),
                    )
                }

                // "New from" alternates its two meanings of new: an album the
                // listener added this week, then one released this year. The
                // pool rotates by [seed], so a pull asks for different ones;
                // with neither list holding anything, the latest additions do.
                val weekAgo = LocalDate.now().minusDays(NEW_THIS_WEEK_DAYS)
                val addedThisWeek = added.filter { album ->
                    runCatching { LocalDate.parse(album.created.orEmpty().take(10)) }
                        .getOrNull()
                        ?.let { !it.isBefore(weekAgo) } == true
                }
                val pool = alternate(addedThisWeek, releasedThisYear.await()).distinctBy { it.id }
                val releases = if (pool.isEmpty()) {
                    added.take(LATEST_RELEASES)
                } else {
                    val start = if (pool.size <= LATEST_RELEASES) 0 else roll.nextInt(pool.size)
                    (pool + pool).drop(start).take(LATEST_RELEASES)
                }
                val newFrom = releases.map { album ->
                    TopPick(
                        kind = TopPickKind.LATEST_RELEASE,
                        title = album.name,
                        subtitle = "Album · ${album.year ?: ""}".trimEnd(' ', '·'),
                        artistName = album.artist,
                        images = covers(listOf(album)),
                        browseId = albumBrowseId(album.id),
                    )
                }
                val stations = artists.take(ARTIST_STATIONS).map(::artistStation)
                val byHour = moodForHour(LocalTime.now().hour)
                val moods = (listOf(byHour) + TOP_PICK_MOODS.filter { it != byHour }.shuffled(roll))
                    // A mood nothing can fill — no AudioMuse and no genre tag
                    // for it — drops out rather than drawing a dead tile.
                    .mapNotNull { mood ->
                        // The day's, not [seed]'s: the card and the mood's
                        // own tile are one mix, prepared once — a pull
                        // reshuffles the row, not what each mood plays.
                        val spec = moodSpec(mood, LocalDate.now().toEpochDay()) ?: return@mapNotNull null
                        TopPick(
                            kind = TopPickKind.MOOD,
                            mood = mood,
                            browseId = mix(mood.name.lowercase().replace('_', ' '), spec),
                        )
                    }
                val liked = starred.await()

                // Dealt out rather than grouped, so the row never runs four
                // moods or three releases in a row as it scrolls.
                val dealt = deal(
                    newFrom,
                    stations,
                    listOf(station(TopPickKind.PERSONAL_STATION, "My Supermix", supermixSpec(artists))),
                    moods,
                    listOf(
                        mixCard("New Releases", "Added to your library lately", "New Release Mix", "albums:newest", covers(added.take(2))),
                        mixCard("Replay Mix", "What you have been playing", "Replay Mix", "albums:recent", covers(recent.await().take(2))),
                        mixCard(
                            "Liked Music", "Your starred songs", "Liked Music", "starred",
                            liked.firstOrNull()?.coverArt?.let { listOf(subsonic.coverArtUrl(it)) }.orEmpty(),
                        ),
                    ),
                    // What the library holds near their taste and they never
                    // played; without AudioMuse, whatever the server draws.
                    listOf(
                        station(
                            TopPickKind.DISCOVERY_STATION, "Discover Mix",
                            if (audiomuse() != null && !Suggestions.latest(serverKey(subsonic))?.unheard.isNullOrEmpty()) "unheard" else "random",
                        ),
                    ),
                )
                // Kept for the next open: the shelf reads it before the server
                // is asked, whatever rotation named it.
                if (serverOnline.value) SubsonicLibraryCache.storeTopPicks(dealt)
                dealt
            }
        }.getOrDefault(emptyList())
    }

    /** The moods a Top Picks row carries, the hour's own first — see [moodForHour]. */
    private val TOP_PICK_MOODS = listOf(
        TopPickMood.ENERGY, TopPickMood.RELAX, TopPickMood.FEEL_GOOD,
        TopPickMood.PARTY, TopPickMood.FEELING_BLUE, TopPickMood.FOCUS,
    )

    /** One card from each list in turn, the shorter lists dropping out as they run dry. */
    private fun <T> deal(vararg lists: List<T>): List<T> {
        val result = mutableListOf<T>()
        var round = 0
        while (result.size < lists.sumOf { it.size }) {
            lists.forEach { list -> list.getOrNull(round)?.let(result::add) }
            round++
        }
        return result
    }

    /** The elements of [first] and [second] in turn, each other — see the Top Picks' "New from". */
    private fun <T> alternate(first: List<T>, second: List<T>): List<T> = deal(first, second)

    /** The tracks behind "My Supermix": the artists played most, or the starred songs with none. */
    private fun supermixSpec(artists: List<SubsonicAlbum>): String =
        artists.take(SUPERMX_ARTISTS).joinToString(",") { it.artistId.orEmpty() }.ifEmpty { "starred" }
            .let { if (it == "starred") it else "artists:$it" }


    /** An album filed under no one in particular makes no artist's mix. */
    private val NOT_AN_ARTIST = setOf("various artists", "various", "va", "[various artists]", "multiple artists")

    private fun isAnArtist(name: String): Boolean =
        name.trim().trim('[', ']').lowercase() !in NOT_AN_ARTIST

    private const val SHARE_KBPS = 320

    /** Enough for a few seconds under a card, and quick to start on a phone network. */
    private const val CLIP_KBPS = 192
    private const val MIX_ROWS = 40
    /** How many tracks AudioMuse is asked for behind a mix of [MIX_ROWS] — see [MixRotation]. */
    private const val MIX_POOL = 200
    /** How many times over what a radio needs is there to choose from, and how much of a say the taste has in it: it is about its seed. */
    private const val RADIO_AMONG = 3
    private const val RADIO_SAY = 0.5
    /** How far back the new albums are looked through, how many are shown, and how many of them may lead. */
    const val ADDED_AMONG = 40
    private const val ADDED_CARDS = 14
    private const val ADDED_LEADING = 4
    /** A tap waits on this answer, and a stand-in is ready when it doesn't come. */
    private const val MIX_TIMEOUT_SEC = 20L
    private const val ALBUMS_PER_MIX = 10
    private const val ARTIST_MIXES = 8
    private const val SUPERMX_ARTISTS = 3
    private const val LATEST_RELEASES = 2
    private const val ARTIST_STATIONS = 3
    private const val NEW_THIS_WEEK_DAYS = 7L
    private const val EXPLORE_GENRES = 12
    private const val AI_PLAYLISTS = 6
    private const val AI_TRACKS = 25

    /** The settings the daily names are drawn over — paired with [AI_FLAVORS]. */
    private val AI_SCENES = listOf(
        "Late Night", "Sunday Morning", "Road Trip", "Rainy Afternoon", "Workout",
        "Golden Hour", "Deep Focus", "Kitchen Dance", "Night Drive", "Bonfire",
        "City Walk", "Study Session", "Sunset", "Throwback", "Neon Nights",
        "Coffee Break", "Wind Down", "House Party", "Long Flight", "Early Shift",
    )
    private val AI_FLAVORS = listOf("Mix", "Vibes", "Selection", "Energy", "Session", "Hour", "Mood")


    // ── Ids ─────────────────────────────────────────────────────────────

    // The prefixes and their builders live on the shared row conversion —
    // see SubsonicSongs — so a track's artistId/albumId are routable from
    // the moment the row exists. Re-exported here because this object is
    // what the screens name.
    val ALBUM_PREFIX = SubsonicSongs.ALBUM_PREFIX
    val ARTIST_PREFIX = SubsonicSongs.ARTIST_PREFIX
    val PLAYLIST_PREFIX = SubsonicSongs.PLAYLIST_PREFIX
    val GENRE_PREFIX = SubsonicSongs.GENRE_PREFIX
    val MOOD_PREFIX = SubsonicSongs.MOOD_PREFIX
    val MIX_PREFIX = SubsonicSongs.MIX_PREFIX
    val LOCAL_SMART_PREFIX = SubsonicSongs.LOCAL_SMART_PREFIX

    fun albumBrowseId(id: String) = SubsonicSongs.albumBrowseId(id)
    fun artistBrowseId(id: String) = SubsonicSongs.artistBrowseId(id)
    fun playlistBrowseId(id: String) = SubsonicSongs.playlistBrowseId(id)
    fun genreBrowseId(genre: String) = SubsonicSongs.genreBrowseId(genre)
    fun moodBrowseId(mood: String) = SubsonicSongs.moodBrowseId(mood)
    fun isSubsonicBrowseId(browseId: String) = SubsonicSongs.isSubsonicBrowseId(browseId)

    /** The entity id a browse id carries, or null. */
    fun entityOf(browseId: String): String? = when {
        browseId.startsWith(ALBUM_PREFIX) -> browseId.removePrefix(ALBUM_PREFIX)
        browseId.startsWith(ARTIST_PREFIX) -> browseId.removePrefix(ARTIST_PREFIX)
        browseId.startsWith(PLAYLIST_PREFIX) -> browseId.removePrefix(PLAYLIST_PREFIX)
        browseId.startsWith(GENRE_PREFIX) -> browseId.removePrefix(GENRE_PREFIX)
        browseId.startsWith(MOOD_PREFIX) -> browseId.removePrefix(MOOD_PREFIX)
        browseId.startsWith(LOCAL_SMART_PREFIX) -> browseId.removePrefix(LOCAL_SMART_PREFIX)
        else -> null
    }

    // ── Stars and song facts ─────────────────────────────────────────────

    /**
     * Whether a row is one of this library's own. A `src:` key minted by any
     * source parses — see [SubsonicSongs.parsePackedId] — so the key's server
     * is looked up and asked whether it is an enabled Subsonic one, the same
     * check the scrobbler and the autoplay seed make.
     */
    fun owns(videoId: String): Boolean = sourceOf(videoId) != null

    /**
     * The source one packed row came from, with the track id its server knows
     * it by — or null when the row belongs to another kind of source. The row
     * names its own server rather than falling back to [activeSource], which
     * is the first enabled one and not necessarily the one this track is on.
     */
    private fun sourceOf(videoId: String): Pair<SubsonicSource, String>? {
        val (serverId, trackId) = SubsonicSongs.parsePackedId(videoId) ?: return null
        val config = SourceRegistry.config(serverId)
            ?.takeIf { it.kind == SourceKind.SUBSONIC && it.enabled }
            ?: return null
        // The registry's warm instance when it has one — its client is kept,
        // so cover-art URLs and the connection stay stable — falling back to
        // a fresh one for a config that has not been published yet.
        val source = (SourceRegistry.instance(serverId) as? SubsonicSource) ?: SubsonicSource(config)
        return source to trackId
    }

    /**
     * Stars or unstars one of this library's own tracks. It shows at once and
     * everywhere, and is kept on the device until [sendStars] has told the
     * server it came from.
     */
    suspend fun markStar(videoId: String, starredNow: Boolean) {
        val (source, id) = sourceOf(videoId) ?: return
        SubsonicLibraryCache.ensureLoaded()
        // A download may go by the id its song had before it was replaced.
        val trackId = SubsonicLibraryCache.currentId(id)
        if (SubsonicLibraryCache.markLost(trackId, starredNow)) return
        val row = SubsonicLibraryCache.songById(trackId)?.copy(starred = java.time.Instant.now().toString())
        SubsonicLibraryCache.markStar(SubsonicSongs.packedId(source.config.id, trackId), trackId, starredNow, row)
    }

    private val sendingStars = kotlinx.coroutines.sync.Mutex()

    /**
     * Tells the server of every star it is still owed. One it cannot be
     * reached for stays owed; one it refuses outright is put back as it was.
     */
    suspend fun sendStars() = sendingStars.withLock {
        SubsonicLibraryCache.ensureLoaded()
        for (write in SubsonicLibraryCache.pendingStars()) {
            val subsonic = sourceOf(write.videoId)?.first?.client() ?: continue
            val what = "${if (write.starred) "star" else "unstar"} of ${write.trackId}"
            try {
                if (write.starred) subsonic.star(listOf(write.trackId)) else subsonic.unstar(listOf(write.trackId))
                SubsonicLibraryCache.settleStar(write)
                // Its row was not to hand when it was tapped: the list has it now.
                if (write.starred && write.row == null) runCatching { refreshStarred(subsonic) }
                TrackLog.d(TAG, "$what taken by the server")
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                // The API's own error codes are below 100; an HTTP status is
                // the way there failing, not an answer about this song.
                val refused = failure is SubsonicException && failure.code in 0..99 && !failure.isAuthFailure
                TrackLog.w(TAG, "$what ${if (refused) "refused" else "kept for later"}: ${failure.message}")
                if (refused) SubsonicLibraryCache.refuseStar(write)
            }
        }
    }

    /**
     * The server's starred songs, stored on the way: whoever reads the list
     * for a purpose of its own — the page, a mix, the downloads — leaves
     * every star in the app agreeing with what it read. The downloads used to
     * keep the answer to themselves, and saved songs whose star stayed empty.
     */
    suspend fun refreshStarred(subsonic: SubsonicClient): List<SubsonicSong> {
        readStarred(subsonic)
        return SubsonicLibraryCache.cachedStarred()
    }

    /** [refreshStarred], with the starred albums and artists that come in the same answer. */
    internal suspend fun readStarred(subsonic: SubsonicClient): SubsonicStarred2 {
        // What it held before is what tells a star that has gone missing.
        SubsonicLibraryCache.ensureLoaded()
        val askedAt = System.currentTimeMillis()
        val answer = subsonic.starred()
        val rows = answer.song
        // A server that has lost sight of its music folder answers with no
        // stars and no albums either. That is not the listener's doing.
        if (rows.isEmpty() && SubsonicLibraryCache.cachedStarred().isNotEmpty() &&
            subsonic.albums(type = "alphabeticalByName", size = 1, offset = 0).isEmpty()
        ) throw java.io.IOException("The server answered with an empty library")
        SubsonicLibraryCache.storeStarred(rows, askedAt)
        return answer
    }

    /**
     * The songs downloaded for being starred, by the ids they had then. The
     * list only ever grows, so it remembers stars the server has lost.
     */
    internal var likedDownloads: () -> List<Song> = {
        com.spacemusic.download.Downloads.likedDownloads()
    }

    /**
     * Hands the stars of songs replaced on the server to the copies that took
     * their place. Once the library has been read whole, and not before: a
     * song is only gone when all of it was seen.
     */
    suspend fun carryStars(subsonic: SubsonicClient) {
        val key = serverKey(subsonic)
        val saved = likedDownloads().mapNotNull { song ->
            val (server, id) = SubsonicSongs.parsePackedId(song.videoId) ?: return@mapNotNull null
            SubsonicSong(id = id, title = song.title, album = song.albumName, artist = song.artist)
                .takeIf { server == key }
        }
        val copies = SubsonicLibraryCache.carryStars(saved)
        if (copies.isEmpty()) return
        TrackLog.d(TAG, "stars handed on to ${copies.size} replaced songs")
        copies.forEach { markStar(SubsonicSongs.packedId(key, it.id), true) }
        sendStars()
    }

    /** The starred songs as the device holds them, for the Library page to follow a star as it is tapped. */
    suspend fun likedSongs(): List<Song>? {
        val subsonic = client() ?: return null
        val key = serverKey(subsonic)
        return SubsonicLibraryCache.cachedStarred().map { SubsonicSongs.songOf(it, key, subsonic) }
    }

    /** Whether a track is starred — see [SubsonicLibraryCache.starredTracks]. */
    fun isTrackStarred(videoId: String): Boolean {
        val (_, trackId) = SubsonicSongs.parsePackedId(videoId) ?: return false
        return SubsonicLibraryCache.isTrackStarred(trackId)
    }

    /**
     * Stars or unstars one artist, on the active library's server, by the
     * [toggleAlbumStar]'s rules: the answer is whether the server took it,
     * and an accepted write is spliced into the cache's starred-artist list
     * so the artist page's heart, the Library shelf and offline agree at
     * once. The artist row rides along when the cache has it; otherwise the
     * server's own is fetched — a starred shelf wants a whole row.
     */
    suspend fun toggleArtistStar(artistId: String, likedNow: Boolean): Boolean {
        val subsonic = client() ?: return false
        return runCatching {
            if (likedNow) subsonic.starArtists(listOf(artistId)) else subsonic.unstarArtists(listOf(artistId))
            val row = SubsonicLibraryCache.artistById(artistId)
                ?: subsonic.artist(artistId)
            SubsonicLibraryCache.spliceStarredArtist(likedNow, artistId, row)
            TrackLog.d(TAG, "${if (likedNow) "starred" else "unstarred"} artist $artistId on the server")
            true
        }.onFailure {
            TrackLog.w(TAG, "${if (likedNow) "star" else "unstar"} of artist $artistId failed: ${it.message}")
        }.getOrDefault(false)
    }

    /** Whether an artist is on the cache's starred-artist list, by its raw artist id. */
    fun isArtistStarred(artistId: String): Boolean = SubsonicLibraryCache.isArtistStarred(artistId)

    /**
     * Stars or unstars one album — the artist star's album twin, by the
     * albumId parameter: the server answers ok either way, and only the
     * right parameter actually stores the star. The cache is spliced as the
     * write lands, so the page's heart, the notification's read and the
     * Library's Favorite albums shelf agree immediately.
     */
    suspend fun toggleAlbumStar(albumId: String, likedNow: Boolean): Boolean {
        val subsonic = client() ?: return false
        val ok = runCatching {
            if (likedNow) subsonic.starAlbums(listOf(albumId)) else subsonic.unstarAlbums(listOf(albumId))
        }.isSuccess
        if (!ok) return false
        val row = SubsonicLibraryCache.albumById(albumId) ?: runCatching { subsonic.album(albumId) }.getOrNull()
        SubsonicLibraryCache.spliceStarredAlbum(likedNow, albumId, row)
        return true
    }

    fun isAlbumStarred(albumId: String): Boolean = SubsonicLibraryCache.isAlbumStarred(albumId)

    /** The cap the artist page's stand-in song list carries — the screen stops at twenty. */
    private const val MAX_ARTIST_PAGE_SONGS = 20

    /** How many of an artist's tracks this account starred — the Liked songs card's count. */
    fun artistLikedSongsCount(artistId: String): Int =
        SubsonicLibraryCache.cachedStarred().count { it.artistId == artistId }

    /**
     * The artwork the Liked songs card wears: the artist's own cover, their
     * first liked track's sleeve standing in when the server never sent one.
     */
    suspend fun artistLikedSongsArtwork(artistId: String): String? {
        val subsonic = client() ?: return null
        val artist = SubsonicLibraryCache.artistById(artistId)
        artist?.artistImageUrl?.let { return it }
        artist?.coverArt?.let { return subsonic.coverArtUrl(it) }
        return SubsonicLibraryCache.cachedStarred()
            .firstOrNull { it.artistId == artistId }
            ?.coverArt
            ?.let { subsonic.coverArtUrl(it) }
    }

    /**
     * The library's own facts about one track: play count, release year,
     * genre — the Song Info a server can answer that YouTube cannot.
     */
    suspend fun songInfo(videoId: String): SongFacts? {
        val (source, trackId) = sourceOf(videoId) ?: return null
        val subsonic = source.client() ?: return null
        return runCatching {
            val row = rowOf(subsonic, trackId) ?: return@runCatching null
            SongFacts(
                album = row.album,
                playCount = row.playCount ?: 0L,
                starred = SubsonicLibraryCache.isTrackStarred(trackId),
                year = row.year,
                genre = row.genre,
                format = listOfNotNull(
                    row.suffix?.uppercase(),
                    row.bitRate?.let { "${it}kbps" },
                    row.bitDepth?.let { "$it-bit" },
                    row.samplingRate?.let { "%.1fkHz".format(it / 1000.0) },
                ).joinToString(" · "),
            )
        }.getOrNull()
    }

    /**
     * A direct, playable URL for one of this library's tracks, transcoded by
     * the server to AAC — for a reader that has to decode whatever the library
     * holds, where a FLAC or an exotic codec would not be guaranteed to. The
     * lyrics share video cuts its audio from this, and the Recap's clips and
     * Automix's analysis read the same transcode.
     *
     * The format is the one every capped stream is asked for — the client's
     * own [SubsonicClient.TRANSCODE_FORMAT], left unnamed here so this cannot
     * pin a second codec while the rest of the app plays another. It did,
     * to MP3, long after playback had moved on.
     */
    suspend fun shareStreamUrl(videoId: String): String? {
        val (source, trackId) = sourceOf(videoId) ?: return null
        val subsonic = source.client() ?: return null
        return runCatching { subsonic.streamUrl(trackId, SHARE_KBPS) }.getOrNull()
    }

    /** Where to read a few seconds of a track from the middle of: see [clipStream]. */
    class ClipStream(val url: String, val startMs: Long)

    /**
     * A stream of one of this library's tracks to be heard from [startMs] on,
     * reading next to nothing before it.
     *
     * A transcode comes down a pipe and cannot be opened in the middle, so it
     * is asked to *begin* there, on a server that can. Everything else is read
     * as stored: a file with a length, which the player seeks in by itself.
     */
    suspend fun clipStream(videoId: String, startMs: Long): ClipStream? {
        val (source, trackId) = sourceOf(videoId) ?: return null
        val subsonic = source.client() ?: return null
        return runCatching {
            if (TranscodeOffset.startsPartWay(source.configId, trackId, CLIP_KBPS)) {
                ClipStream(subsonic.streamUrl(trackId, CLIP_KBPS, offsetSec = (startMs + 500L) / 1_000L), 0L)
            } else {
                ClipStream(subsonic.streamUrl(trackId), startMs)
            }
        }.getOrNull()
    }

    /**
     * The album and artist pages one of this library's tracks belongs to, as
     * the row the server holds for it — the same answer [toggleAlbumStar]'s row
     * gives, for a track that reached the screen without them. A row off a
     * home shelf carries only its id; this is what lets its menu open the
     * album and the artist, where YouTube's watch page answered before.
     */
    suspend fun trackLinks(videoId: String): Song? {
        val (source, trackId) = sourceOf(videoId) ?: return null
        val subsonic = source.client() ?: return null
        return runCatching {
            val row = rowOf(subsonic, trackId) ?: return@runCatching null
            SubsonicSongs.songOf(row, source.config.id, subsonic)
        }.getOrNull()
    }

    /** One track as the server has it now, or as last synced when it can't be asked. */
    private suspend fun rowOf(subsonic: SubsonicClient, trackId: String): SubsonicSong? =
        runCatching { subsonic.call("getSong.view", listOf("id" to trackId)).song }.getOrNull()
            ?: run {
                SubsonicLibraryCache.ensureSongsLoaded()
                SubsonicLibraryCache.songById(trackId)
            }

    /** What the library knows about one of its tracks, for Song Info. */
    data class SongFacts(
        val album: String?,
        val playCount: Long,
        val starred: Boolean,
        val year: Int?,
        val genre: String?,
        val format: String?,
    )

    /**
     * The packed server key that [SubsonicSongs] rows carry — the active
     * source's config id, since that is what the packed id needs to route a
     * play back to the server the row came from.
     */
    private fun serverKey(subsonic: SubsonicClient): String =
        activeSource()?.config?.id ?: run {
            // Unreachable while the screens check [activeSource] first; kept
            // as an exception rather than a default so a race between the
            // mode switch and a read surfaces loudly in testing rather than
            // silently queueing rows against a server that is no longer
            // there.
            throw IllegalStateException("no active Subsonic source")
        }

    /**
     * An AudioMuse row as a queueable [Song]. AudioMuse names tracks by
     * the media server's own item id, so the row is looked up — its title and
     * artist are the analysis' own copy, which can differ from the library's,
     * and the queue should carry the library's. The synced copy answers
     * first: a request per track was most of the wait before a mix played.
     */
    private suspend fun AudioMuseTrack.rowAsSong(
        subsonic: SubsonicClient,
        key: String,
    ): Song? = runCatching {
        SubsonicLibraryCache.ensureSongsLoaded()
        (SubsonicLibraryCache.songById(itemId) ?: rowOf(subsonic, itemId))
            ?.let { row -> SubsonicSongs.songOf(row, key, subsonic) }
    }.getOrNull()

    /**
     * A playlist's line under its name: its count and its owner, and that it
     * is a smart one. Asked of `SmartPlaylists` rather than carried on the
     * row — the Subsonic API has no way to say a playlist is smart, so the
     * server's own list is the only place that knows.
     */
    private fun playlistSubtitle(songCount: Int, owner: String?, id: String): String =
        (if (SmartPlaylists.isOnServer(id)) "Smart playlist · " else "") +
            songsLabel(songCount) +
            owner?.let { " · $it" }.orEmpty()

    private fun playlistSubtitle(playlist: SubsonicPlaylist): String =
        playlistSubtitle(playlist.songCount, playlist.owner, playlist.id)

    private fun playlistSubtitle(playlist: SubsonicPlaylistWithInfo): String =
        playlistSubtitle(playlist.songCount, playlist.owner, playlist.id)

    /** Cover art big enough for a page header. */
    private const val HEADER_ART = 600

    /**
     * The size a header asks for: with covers in high quality the original,
     * which is the copy the rows and the player have already downloaded.
     */
    private val headerArt: Int? get() = SubsonicSongs.rowArtPxOverride?.let { HEADER_ART }
}
