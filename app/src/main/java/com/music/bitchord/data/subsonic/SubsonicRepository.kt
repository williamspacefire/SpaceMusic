package com.music.bitchord.data.subsonic

import com.music.bitchord.data.audiomuse.AudioMuseClient
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.audiomuse.AudioMuseTrack
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.ArtistPage
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.subsonic.SubsonicAlbum
import com.music.bitchord.data.subsonic.SubsonicGenre
import com.music.bitchord.data.subsonic.SubsonicArtistIndex
import com.music.bitchord.data.subsonic.SubsonicPlaylist
import com.music.bitchord.data.subsonic.SubsonicSong
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.DetailPage
import com.music.bitchord.data.model.UserPlaylist
import com.music.bitchord.data.model.HomeFeed
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.TopPickMood
import com.music.bitchord.data.model.TopPickKind
import com.music.bitchord.data.model.TopPick
import com.music.bitchord.data.model.KeyedMix
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.MoodGenre
import com.music.bitchord.data.model.MoodGenreSection
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UiState
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SubsonicSource
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.LocalTime
import java.time.LocalDate
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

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
private const val TAG = "BitChord"

object SubsonicRepository {

    /**
     * Whether the server answered its last ask. The screens read this to
     * grey a library track they cannot serve offline — nothing else decides
     * it, so a server that came back flips it on the next successful read.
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

    /** The client of the active source, when there is one. */
    suspend fun client(): SubsonicClient? = activeSource()?.client()

    /**
     * The AudioMuse client of the configured recommendation server, or null
     * when none is configured. Its answers are trusted to name this
     * library's tracks because the server it analyses is the same one the
     * app plays from — the one configuration step is pointing both at the
     * same library.
     */
    fun audiomuse(): AudioMuseClient? {
        val url = AppSettings.audiomuseUrl.value
        if (url.isBlank()) return null
        val key = AppSettings.audiomuseApiKey.value
        return AudioMuseClient(
            baseUrl = url,
            authHeader = key.takeIf { it.isNotBlank() }?.let { "Bearer $it" },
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
     * Shape-compatible with [com.music.bitchord.data.YtMusicRepository.home]
     * so the home screen consumes either without branching.
     */
    suspend fun home(): Result<HomeFeed> {
        val remote = homeRemote().also { serverOnline.value = it.isSuccess }
        return remote
    }

    /**
     * The home feed as the cache can build it — the server's own shelves from
     * what was last synced. What needs a live service (AudioMuse's mixes, the
     * moods) is absent, and "Recently played"/"Most played" read as newest
     * since the cache holds no play accounting. Null when nothing is synced.
     */
    suspend fun homeFromCache(): HomeFeed? {
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        if (!SubsonicLibraryCache.hasData()) return null
        val subsonic = client() ?: return null
        val key = serverKey(subsonic)
        val newest = SubsonicLibraryCache.albumsAsListed("newest", 14)
        val genres = SubsonicLibraryCache.cachedGenres().map { name ->
            SubsonicGenre(value = name, songCount = SubsonicLibraryCache.songsByGenre(name, Int.MAX_VALUE).size)
        }
        val aiCards = SubsonicLibraryCache
            .aiPlaylistsOf(LocalDate.now().toEpochDay())
            .ifEmpty { SubsonicLibraryCache.latestAiPlaylists(LocalDate.now().toEpochDay() + 1).orEmpty() }
            .map { playlist ->
                ShelfItem(
                    title = playlist.title,
                    subtitle = "AudioMuse · ${playlist.songs.size} songs",
                    thumbnailUrl = playlist.songs.firstOrNull()?.coverArt?.let { subsonic.coverArtUrl(it) },
                    videoId = null,
                    browseId = SubsonicSongs.mixBrowseId(playlist.title, "ai:${playlist.day}:${playlist.index}"),
                )
            }
        val shelves = buildList {
            recents(subsonic, key, emptyList())?.let(::add)
            quickPicksFromCache(subsonic, key)?.let(::add)
            aiCards.takeIf { it.isNotEmpty() }?.let { add(HomeShelf(title = "Made for you", items = it)) }
            artists(subsonic, newest, emptyList())?.let(::add)
            playlistShelf(subsonic, SubsonicLibraryCache.cachedPlaylists())?.let(::add)
            albumShelf("Recently added", newest, subsonic)?.let(::add)
            genreShelf(subsonic, genres)?.let(::add)
            albumShelf("Rediscover your library", SubsonicLibraryCache.albumsAsListed("random", 10), subsonic)?.let(::add)
            starredShelf(subsonic, key, SubsonicLibraryCache.cachedStarred())?.let(::add)
        }
        return HomeFeed(shelves = shelves, continuation = null)
    }

    /** "Quick picks" from the cache: a track off each album, then the starred ones. */
    private suspend fun quickPicksFromCache(
        subsonic: SubsonicClient,
        key: String,
    ): HomeShelf? = coroutineScope {
        val played = SubsonicLibraryCache.albumsAsListed("newest", QUICK_PICK_ALBUMS)
            .map { album -> async { SubsonicLibraryCache.songsOfAlbum(album.id).firstOrNull() } }
            .awaitAll()
            .filterNotNull()
        val songs = (played + SubsonicLibraryCache.cachedStarred())
            .distinctBy { it.id }
            .take(QUICK_PICK_ROWS)
            .map { row -> SubsonicSongs.songOf(row, key, subsonic) }
        songShelf("Quick picks", songs, ShelfLayout.LIST)
    }

    private suspend fun homeRemote(): Result<HomeFeed> = runCatching {
        val subsonic = client()
            ?: return@runCatching HomeFeed(shelves = emptyList(), continuation = null)
        val key = serverKey(subsonic)
        coroutineScope {
            suspend fun albums(type: String, size: Int): List<SubsonicAlbum> =
                runCatching { subsonic.albums(type = type, size = size) }.getOrDefault(emptyList())

            val newest = async { albums("newest", 14) }
            val recent = async { albums("recent", 14) }
            val frequent = async { albums("frequent", 10) }
            val random = async { albums("random", 10) }
            val playlists = async { runCatching { subsonic.playlists() }.getOrDefault(emptyList()) }
            val starred = async { runCatching { subsonic.starred() }.getOrDefault(emptyList()) }
            val genres = async { runCatching { subsonic.genres() }.getOrDefault(emptyList()) }
            awaitAll(newest, recent, frequent, random, playlists, starred, genres)

            val shelves = buildList {
                recents(subsonic, key, recent.await())?.let(::add)
                quickPicks(subsonic, key, starred.await(), recent.await())?.let(::add)
                artists(subsonic, recent.await(), frequent.await())?.let(::add)
                playlistShelf(subsonic, playlists.await())?.let(::add)
                albumShelf("Recently played", recent.await(), subsonic)?.let(::add)
                albumShelf("Most played", frequent.await(), subsonic)?.let(::add)
                genreShelf(subsonic, genres.await())?.let(::add)
                albumShelf("Recently added", newest.await(), subsonic)?.let(::add)
                albumShelf("Rediscover your library", random.await(), subsonic)?.let(::add)
                starredShelf(subsonic, key, starred.await())?.let(::add)
            }
            TrackLog.d(TAG, "library home: " + shelves.joinToString { "${it.title}=${it.items.size}" })
            HomeFeed(shelves = shelves, continuation = null)
        }
    }

    /**
     * What AudioMuse adds to [home]: a mix for each mood it found in this
     * collection, and the tracks that sound like the artist played most
     * lately. Both are its own analysis of the listener's files, which is
     * what no amount of server accounting can say.
     *
     * Kept apart from [home] because the text search behind a mix takes
     * seconds: the page shows without these and gains them in place.
     */
    /**
     * [seed] rotates the mood mixes: the query each card is asked with
     * changes with it, so a pull turns the shelf without renaming anything.
     * 0 leaves every mood on its first query.
     */
    /** Whether a two-day generation is walking right now. */
    @Volatile private var aiGenerating = false
    private val aiScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /**
     * The shelves AudioMuse adds to the home feed, built from the cache at
     * once. The two-day generation behind them runs beside this call, not in
     * it: the pipeline takes minutes per playlist, and holding the shelf for
     * it meant minutes of nothing where "Made for you" should be. What is
     * stored shows now; what the walk lands shows on the next refresh.
     */
    suspend fun homeWithAudiomuse(seed: Long = 0): List<HomeShelf> {
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        val muse = audiomuse() ?: return emptyList()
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
            coroutineScope {
                val day = LocalDate.now().toEpochDay()
                val made = async {
                    // The day's AI playlists lead the shelf — new names every
                    // day, generated once and stored — and the mood mixes'
                    // rotation follows the day with them.
                    val ai = aiMixes()
                    val shelf = moodMixes(muse, subsonic, key, day)
                        ?.let { base -> base.copy(items = ai.map { it.item } + base.items) }
                        ?: HomeShelf(title = "Made for you", items = ai.map { it.item })
                    shelf.takeIf { it.items.isNotEmpty() }
                }
                val sounds = async { soundsLike(muse, subsonic, key) }
                listOfNotNull(made.await(), sounds.await())
            }
        }.getOrDefault(emptyList())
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
        return lists.map { playlist ->
            KeyedMix(
                ShelfItem(
                    title = playlist.title,
                    subtitle = "AudioMuse · ${playlist.songs.size} songs",
                    thumbnailUrl = playlist.songs.firstOrNull()?.coverArt?.let { subsonic.coverArtUrl(it) },
                    videoId = null,
                    browseId = SubsonicSongs.mixBrowseId(playlist.title, "ai:${playlist.day}:${playlist.index}"),
                ),
                playlist.title,
            )
        }
    }

    /**
     * The day's generation. AudioMuse's own LLM invents the day's playlist
     * names, then gathers a playlist per name; the results are stored whole,
     * so the day pays the generation once and every open after reads the
     * cache. Names the model answers in any other shape are dropped, and a
     * name whose gathering came up empty is left out.
     */
    private suspend fun generateAiPlaylists(day: Long, subsonic: SubsonicClient, key: String): List<SubsonicLibraryCache.AiPlaylist> {
        val muse = audiomuse() ?: return emptyList()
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
     * Makes sure the two days the shelf draws on — today's and tomorrow's —
     * are stored, generating whichever is missing. Called from the home
     * feed's background load: a launch after midnight fills the new day
     * while yesterday's keeps showing, and a day the AI could not answer
     * simply is retried on the next one.
     */
    private suspend fun ensureAiPlaylists(subsonic: SubsonicClient, key: String) {
        val today = LocalDate.now().toEpochDay()
        for (day in listOf(today, today + 1)) {
            if (SubsonicLibraryCache.aiPlaylistsOf(day).isNotEmpty()) continue
            val rows = generateAiPlaylists(day, subsonic, key)
            if (rows.isNotEmpty()) SubsonicLibraryCache.storeAiPlaylists(day, rows)
        }
    }

    /** "Made for you": the mood mixes' flagships, each opening as a mix page. */
    private suspend fun moodMixes(
        muse: AudioMuseClient,
        subsonic: SubsonicClient,
        key: String,
        seed: Long,
    ): HomeShelf? {
        val items = moodMixCards(subsonic, key, seed)
            .filter { it.englishTitle.endsWith(" Supermix") }
            .map { it.item }
        return HomeShelf(title = "Made for you", items = items, layout = ShelfLayout.CARDS)
            .takeIf { it.items.isNotEmpty() }
    }

    /** "Sounds like …": AudioMuse's blend of the artist played most lately. */
    private suspend fun soundsLike(
        muse: AudioMuseClient,
        subsonic: SubsonicClient,
        key: String,
    ): HomeShelf? {
        val recent = runCatching { subsonic.albums(type = "recent", size = 14) }.getOrDefault(emptyList())
        val seed = recent.firstNotNullOfOrNull { album ->
            album.artistId?.let { it to album.artist }
        } ?: return null
        val songs = runCatching {
            muse.alchemy(addArtistIds = listOf(seed.first), n = SOUNDS_LIKE_ROWS)
                .mapNotNull { track -> track.rowAsSong(subsonic, key) }
        }.getOrDefault(emptyList())
        return songShelf("Sounds like ${seed.second}", songs, ShelfLayout.LIST)
    }

    // ── Server playlists, as the app's own playlist layer ─────────────────

    /**
     * The server's playlists, as the picker and the Library tab read them.
     * The page address rides in [UserPlaylist.browseIdOverride] so a tap
     * opens the server's playlist page; additions still speak the raw id.
     */
    suspend fun serverPlaylists(): List<UserPlaylist> {
        val subsonic = client() ?: return emptyList()
        return runCatching { subsonic.playlists() }.getOrDefault(emptyList()).map { playlist ->
            UserPlaylist(
                playlistId = playlist.id,
                title = playlist.name,
                subtitle = playlistSubtitle(playlist),
                thumbnailUrl = playlist.coverArt?.let { subsonic.coverArtUrl(it) },
                browseIdOverride = playlistBrowseId(playlist.id),
            )
        }
    }

    /** The tracks of one of the server's playlists, as rows that play. */
    suspend fun serverPlaylistSongs(playlistId: String): List<Song> {
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        return runCatching { subsonic.playlist(playlistId)?.entry.orEmpty() }
            .getOrDefault(emptyList())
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
     * "Recents": the tracks played most lately, one row per play — what the
     * player itself heard, newest first, as read back from the server. Until
     * it has heard any, the server's own idea of recent stands in: its most
     * recently played albums, one track each, so no single album fills the
     * shelf. See [SubsonicRecents].
     */
    private suspend fun recents(
        subsonic: SubsonicClient,
        key: String,
        recent: List<SubsonicAlbum>,
    ): HomeShelf? = coroutineScope {
        suspend fun track(id: String): Song? {
            // The list stores playback keys — `src:<config>::<track>` — and
            // the server knows the track part only. Read back with the whole
            // key and every lookup fails, which is exactly what used to
            // happen: the failure fell through to the album fallback and a
            // compilation's track one headlined Recents.
            val (_, trackId) = SubsonicSongs.parsePackedId(id) ?: return null
            return runCatching { subsonic.call("getSong.view", listOf("id" to trackId)).song }
                .onFailure {
                    // A failure here once fell through to the album fallback
                    // silently; name it.
                    TrackLog.w(TAG, "recents read-back failed for $id", it)
                }
                .getOrNull()
                ?.let { row -> SubsonicSongs.songOf(row, key, subsonic) }
        }

        val stored = SubsonicRecents.ids()
            .filterNot { it.isBlank() }
            .distinct()
        val played = stored
            .take(RECENT_ROWS)
            .map { id -> async { track(id) } }
            .awaitAll()
            .filterNotNull()
        // The album list below is for a server that has never heard this
        // listener play anything. A listener whose plays are remembered gets
        // no shelf when the read-backs fail — an album's own first track is
        // not what they played, and putting it up is how "Skin" (track one
        // of the compilation the last single lives on) headlined Recents.
        val songs = when {
            played.isNotEmpty() -> played
            stored.isEmpty() -> recent.take(RECENT_ROWS).map { album ->
                async {
                    runCatching { subsonic.album(album.id)?.song?.firstOrNull()?.id }
                        .getOrNull()
                        ?.let { track(it) }
                }
            }.awaitAll().filterNotNull()
            else -> emptyList()
        }
        songShelf(RECENTS_TITLE, songs, ShelfLayout.LIST)
    }

    /**
     * The listening record: every play this app noted, newest first, each row
     * read back from the server as it is now — the History page's whole list,
     * where the home feed's shelf takes only the leading rows.
     */
    suspend fun listeningHistory(): Result<List<Song>> = runCatching {
        val subsonic = client() ?: return Result.success(emptyList())
        val key = serverKey(subsonic)
        val stored = SubsonicRecents.ids().filterNot { it.isBlank() }.distinct()
        stored.map { id ->
            // Same unpack as [recents]: the list stores playback keys, the
            // server knows the track part only.
            val (_, trackId) = SubsonicSongs.parsePackedId(id) ?: return@map null
            runCatching { subsonic.call("getSong.view", listOf("id" to trackId)).song }
                .getOrNull()
                ?.let { row -> SubsonicSongs.songOf(row, key, subsonic) }
        }.filterNotNull()
    }

    /**
     * "Quick picks": a track off each album played lately, then the starred
     * ones — the two lists that say what this listener is into right now.
     */
    private suspend fun quickPicks(
        subsonic: SubsonicClient,
        key: String,
        starred: List<SubsonicSong>,
        recent: List<SubsonicAlbum>,
    ): HomeShelf? = coroutineScope {
        val played = recent.take(QUICK_PICK_ALBUMS)
            .map { album ->
                async {
                    runCatching { subsonic.album(album.id)?.song.orEmpty() }.getOrDefault(emptyList())
                }
            }
            .awaitAll()
            .mapNotNull { it.firstOrNull() }
        val songs = (played + starred).distinctBy { it.id }.take(QUICK_PICK_ROWS)
            .map { row -> SubsonicSongs.songOf(row, key, subsonic) }
        songShelf("Quick picks", songs, ShelfLayout.LIST)
    }

    private fun starredShelf(subsonic: SubsonicClient, key: String, starred: List<SubsonicSong>): HomeShelf? {
        val items = starred.take(10).map { row ->
            ShelfItem(
                title = row.title,
                subtitle = row.artist.orEmpty(),
                thumbnailUrl = row.coverArt?.let { subsonic.coverArtUrl(it) },
                // The packed id, or the row taps into nothing.
                videoId = SubsonicSongs.packedId(key, row.id),
                browseId = null,
            )
        }
        return (HomeShelf(title = "Starred", items = items, layout = ShelfLayout.LIST))
            .takeIf { items.isNotEmpty() }
    }

    private fun playlistShelf(subsonic: SubsonicClient, list: List<SubsonicPlaylist>): HomeShelf? {
        val items = list.map { playlist ->
            ShelfItem(
                title = playlist.name,
                subtitle = playlistSubtitle(playlist),
                thumbnailUrl = playlist.coverArt?.let { subsonic.coverArtUrl(it) },
                videoId = null,
                browseId = playlistBrowseId(playlist.id),
            )
        }
        return HomeShelf(title = LibraryPage.PLAYLISTS_SHELF, items = items).takeIf { items.isNotEmpty() }
    }

    /** The artists behind the albums played lately and most, each once. */
    private fun artists(
        subsonic: SubsonicClient,
        recent: List<SubsonicAlbum>,
        frequent: List<SubsonicAlbum>,
    ): HomeShelf? {
        val items = (recent + frequent)
            .filter { it.artistId != null }
            .distinctBy { it.artistId }
            .take(ARTIST_CARDS)
            .map { album ->
                ShelfItem(
                    title = album.artist,
                    subtitle = "Artist",
                    thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it) },
                    videoId = null,
                    browseId = album.artistId?.let(::artistBrowseId),
                )
            }
        return HomeShelf(title = "Your artists", items = items).takeIf { items.isNotEmpty() }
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
        HomeShelf(title = "Genres", items = items, layout = ShelfLayout.CARDS)
            .takeIf { items.isNotEmpty() }
    }

    /** The cover of one of a genre's own songs — the tile's face. */
    private suspend fun genreCover(subsonic: SubsonicClient, genre: String): String? =
        runCatching { subsonic.songsByGenre(genre, count = 4) }
            .getOrDefault(emptyList())
            .firstNotNullOfOrNull { row ->
                row.coverArt?.let { subsonic.coverArtUrl(it) }
                    ?: row.parent?.let { subsonic.coverArtUrl(it) }
                    ?: row.albumId?.let { subsonic.coverArtUrl(it) }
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

    private fun albumShelf(
        title: String,
        albums: List<SubsonicAlbum>,
        subsonic: SubsonicClient,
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
        return HomeShelf(title = title, items = items).takeIf { items.isNotEmpty() }
    }

    private fun songShelf(title: String, songs: List<Song>, layout: ShelfLayout): HomeShelf? {
        val items = songs.map { song ->
            ShelfItem(
                title = song.title,
                subtitle = song.artist,
                thumbnailUrl = song.thumbnailUrl,
                videoId = song.videoId,
                browseId = null,
            )
        }
        return HomeShelf(title = title, items = items, layout = layout).takeIf { items.isNotEmpty() }
    }

    /** The home screen's own name for its lead list, which it lays out in two columns. */
    const val RECENTS_TITLE = "Recents"
    private const val RECENT_ROWS = 12
    private const val QUICK_PICK_ALBUMS = 8
    private const val QUICK_PICK_ROWS = 12
    private const val ARTIST_CARDS = 10
    private const val GENRE_CARDS = 10
    private const val MIX_CARDS = 8
    private const val SOUNDS_LIKE_ROWS = 12

    /**
     * One artist, album or playlist page, as the app's detail router reads
     * it. The id carries a prefix — see the `*BrowseId` builders — so a
     * Subsonic page can never collide with a YouTube browse id, and the
     * router can tell which backend to ask without a second field.
     */
    suspend fun detailPage(browseId: String): Result<DetailPage> {
        val remote = detailPageRemote(browseId).also { serverOnline.value = it.isSuccess }
        if (remote.isSuccess) return remote
        // Offline, or the page failed: the cache answers for what it holds.
        return detailPageFromCache(browseId)?.let { Result.success(it) } ?: remote
    }

    /** The page as the cache can build it, or null when it holds nothing by this id. */
    suspend fun detailPageFromCache(browseId: String): DetailPage? {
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
                DetailPage(
                    browseId = browseId,
                    title = album.name,
                    subtitle = album.artist,
                    thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it, HEADER_ART) },
                    songs = songsOf(SubsonicLibraryCache.songsOfAlbum(id)),
                    type = BrowseType.ALBUM,
                    description = album.year?.let { "Released $it" },
                )
            }
            browseId.startsWith(ARTIST_PREFIX) -> {
                val id = entityOf(browseId) ?: return null
                val artist = SubsonicLibraryCache.artistById(id) ?: return null
                val albums = SubsonicLibraryCache.albumsOfArtist(id)
                // YouTube's ranking of this artist's songs, as the cache
                // holds it: the popular ones first, each the server's own
                // row, then whatever else the library holds. Without it the
                // first album's tracks stand in, as the server-only page did.
                val meta = SubsonicLibraryCache.ytArtistOf(id)
                val own = SubsonicLibraryCache.cachedSongs().filter { it.artistId == id }
                val ranked = meta?.popularIds.orEmpty()
                    .mapNotNull { trackId -> own.firstOrNull { it.id == trackId } }
                val rest = (own - ranked.toSet()).sortedBy { it.year ?: 9999 }
                val artistRows = (ranked + rest).take(ARTIST_POPULAR_LIMIT * 2)
                    .map { row -> SubsonicSongs.songOf(row, key, subsonic) }
                DetailPage(
                    browseId = browseId,
                    title = artist.name,
                    subtitle = meta?.monthlyListenerCount ?: "${artist.albumCount} albums",
                    thumbnailUrl = meta?.thumbnailUrl
                        ?: artist.artistImageUrl
                        ?: artist.coverArt?.let { subsonic.coverArtUrl(it, HEADER_ART) },
                    songs = UiState.Success(artistRows),
                    type = BrowseType.ARTIST,
                    sections = if (albums.isEmpty()) emptyList() else listOf(
                        HomeShelf(
                            title = "Albums",
                            items = albums.map { album ->
                                ShelfItem(
                                    title = album.name,
                                    subtitle = "${album.songCount} songs",
                                    thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it) },
                                    videoId = null,
                                    browseId = albumBrowseId(album.id),
                                )
                            },
                        ),
                    ),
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
                    thumbnailUrl = playlist.coverArt?.let { subsonic.coverArtUrl(it, HEADER_ART) },
                    songs = songsOf(SubsonicLibraryCache.songsOfPlaylist(id)),
                    type = BrowseType.PLAYLIST,
                    description = playlist.comment,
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
            browseId.startsWith(ARTIST_PREFIX) -> artistPage(subsonic, key, browseId)
            browseId.startsWith(MIX_PREFIX) -> mixPage(browseId, mixSongs(browseId))
            browseId.startsWith(GENRE_PREFIX) -> genrePage(subsonic, key, browseId)
            else -> throw NoSuchElementException("not a Subsonic browse id: $browseId")
        }
    }

    private suspend fun albumPage(
        subsonic: SubsonicClient,
        key: String,
        browseId: String,
    ): DetailPage {
        val album = subsonic.album(browseId.removePrefix(ALBUM_PREFIX))
            ?: throw NoSuchElementException("album not found")
        return DetailPage(
            browseId = browseId,
            title = album.name,
            subtitle = album.artist,
            thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it, HEADER_ART) },
            songs = UiState.Success(
                album.song.map { row -> SubsonicSongs.songOf(row, key, subsonic) },
            ),
            type = BrowseType.ALBUM,
            description = album.year?.let { "Released $it" },
        )
    }

    private suspend fun playlistPage(
        subsonic: SubsonicClient,
        key: String,
        browseId: String,
    ): DetailPage {
        val playlist = subsonic.playlist(browseId.removePrefix(PLAYLIST_PREFIX))
            ?: throw NoSuchElementException("playlist not found")
        return DetailPage(
            browseId = browseId,
            title = playlist.name,
            subtitle = playlistSubtitle(playlist),
            thumbnailUrl = playlist.coverArt?.let { subsonic.coverArtUrl(it, HEADER_ART) },
            songs = UiState.Success(
                playlist.entry.map { row -> SubsonicSongs.songOf(row, key, subsonic) },
            ),
            type = BrowseType.PLAYLIST,
            description = playlist.comment,
        )
    }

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
        val songs = metadata?.popular.orEmpty()
            // With no ranking to show, the first album's tracks in release
            // order are the page's song rows — the API has no per-artist
            // song list beyond the albums.
            .ifEmpty {
                albums.firstOrNull()
                    ?.let { first -> subsonic.album(first.id)?.song.orEmpty() }
                    .orEmpty()
                    .map { row -> SubsonicSongs.songOf(row, key, subsonic) }
            }
        return DetailPage(
            browseId = browseId,
            title = artist.name,
            subtitle = metadata?.monthlyListenerCount ?: "${artist.albumCount} albums",
            thumbnailUrl = artist.artistImageUrl
                ?: metadata?.thumbnailUrl
                ?: artist.coverArt?.let { subsonic.coverArtUrl(it, HEADER_ART) },
            songs = UiState.Success(songs),
            type = BrowseType.ARTIST,
            sections = if (albums.isEmpty()) {
                emptyList()
            } else {
                listOf(
                    HomeShelf(
                        title = "Albums",
                        items = albums.map { album ->
                            ShelfItem(
                                title = album.name,
                                subtitle = "${album.songCount} songs",
                                thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it) },
                                videoId = null,
                                browseId = albumBrowseId(album.id),
                            )
                        },
                    ),
                )
            },
            description = info?.biography ?: metadata?.description,
            monthlyListenerCount = metadata?.monthlyListenerCount,
        )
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

    /** What YouTube adds to a library artist's page. */
    internal data class ArtistMetadata(
        val popular: List<Song>,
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
        val byArtist = runCatching {
            subsonic.search(artist.name, songCount = 200, artistCount = 0, albumCount = 0).song
                .filter { it.artistId == artist.id }
        }.getOrDefault(emptyList())
        val rows = byArtist.map { row -> SubsonicSongs.songOf(row, key, subsonic) }
        val popular = page.songs.take(ARTIST_POPULAR_LIMIT)
            .mapNotNull { hit -> TrackMatcher.best(rows, TrackMatcher.targetOf(hit)) }
            .distinctBy { it.videoId }
        // Kept with the offline library, so the artist page opens ranked
        // from the cache and this network read is only a refresh.
        SubsonicLibraryCache.storeYtArtist(
            SubsonicLibraryCache.YtArtistMeta(
                artistId = artist.id,
                popularIds = popular.map { row ->
                    // The server's own track id, out of the packed row id.
                    SubsonicSongs.parsePackedId(row.videoId)?.second ?: row.videoId
                },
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
        val browseId = YtMusicRepository.searchPage(name, SearchFilter.ARTISTS)
            .getOrNull()
            ?.rows
            .orEmpty()
            .filterIsInstance<SearchResult.Browse>()
            .map { it.item }
            .firstOrNull { it.title.equals(name, ignoreCase = true) }
            ?.browseId
            ?: return null
        return YtMusicRepository.artistPage(browseId).getOrNull()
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
        val remote = searchRemote(query, filter).also { serverOnline.value = it.isSuccess }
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
                runCatching {
                    subsonic.search(
                        query,
                        songCount = if (songs) SEARCH_SONGS else 0,
                        artistCount = if (artists) SEARCH_ARTISTS else 0,
                        albumCount = if (albums) SEARCH_ALBUMS else 0,
                    )
                }.getOrNull()
            }
            val lists = async {
                if (!playlists) emptyList()
                else runCatching { subsonic.playlists() }.getOrDefault(emptyList())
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
            if (songs) page?.song?.forEach { add(track(it)) }
            if (artists) page?.artist?.forEach { add(artist(it)) }
            if (albums) page?.album?.forEach { add(album(it)) }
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
        val genres = subsonic.genres().sortedByDescending { it.songCount }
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
        val pool = subsonic.songsByGenre(genre, count = page * 3)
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
            serverOnline.value = result.isSuccess
            // A silent failure here used to look like "the server has no
            // playlists" — the page fell back to its offline copy without a
            // word. Name it.
            result.onFailure { TrackLog.w(TAG, "library page failed: ${it.message}", it) }
        }
        if (remote.isSuccess) return remote
        // Offline: the starred songs are the liked list, from the cache.
        SubsonicLibraryCache.ensureLoaded()
        if (!SubsonicLibraryCache.hasData()) return remote
        val subsonic = client() ?: return remote
        val key = serverKey(subsonic)
        return Result.success(
            LibraryPage(
                likedSongs = SubsonicLibraryCache.cachedStarred()
                    .map { row -> SubsonicSongs.songOf(row, key, subsonic) },
                librarySongs = emptyList(),
                // Offline the playlists are the cache's copy of the server's
                // own — the page still names them even when it can't ask.
                shelves = listOfNotNull(
                    playlistShelf(subsonic, SubsonicLibraryCache.cachedPlaylists()),
                ),
            ),
        )
    }

    private suspend fun libraryRemote(): Result<LibraryPage> = runCatching {
        val subsonic = client()
            ?: return@runCatching LibraryPage(emptyList(), emptyList(), emptyList())
        val key = serverKey(subsonic)
        coroutineScope {
            val playlists = async<List<SubsonicPlaylist>> { runCatching { subsonic.playlists() }.getOrDefault(emptyList()) }
            val starred = async<List<SubsonicSong>> { runCatching { subsonic.starred() }.getOrDefault(emptyList()) }
            val starredArtists = async<List<SubsonicArtist>> { runCatching { subsonic.starredArtists() }.getOrDefault(emptyList()) }
            val artists = async<List<SubsonicArtistIndex>> { runCatching { subsonic.artists() }.getOrDefault(emptyList()) }
            awaitAll(playlists, starred, starredArtists, artists)
            TrackLog.d(
                TAG,
                "library page: playlists=${playlists.await().size} starred=${starred.await().size} " +
                    "starredArtists=${starredArtists.await().size} artists=${artists.await().size}",
            )

            val shelves = buildList {
                playlists.await().takeIf { it.isNotEmpty() }?.let { list ->
                    add(
                        HomeShelf(
                            title = "Playlists",
                            items = list.map { playlist ->
                                ShelfItem(
                                    title = playlist.name,
                                    subtitle = playlistSubtitle(playlist),
                                    thumbnailUrl = playlist.coverArt?.let { subsonic.coverArtUrl(it) },
                                    videoId = null,
                                    browseId = playlistBrowseId(playlist.id),
                                )
                            },
                        ),
                    )
                }
                starredArtists.await()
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
                artists.await()
                    .flatMap { index -> index.artist }
                    .takeIf { it.isNotEmpty() }
                    ?.let { artistList ->
                        add(
                            HomeShelf(
                                title = "Artists",
                                items = artistList.map { artist ->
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
                }
            LibraryPage(
                likedSongs = starred.await().map { row ->
                    SubsonicSongs.songOf(row, key, subsonic)
                },
                librarySongs = emptyList(),
                shelves = shelves,
            )
        }
    }

    // ── Recommendations (AudioMuse first) ─────────────────────────────────

    /**
     * Radio seeded by one track of the library.
     *
     * AudioMuse, when configured, is the answer — its sonic analysis of
     * the user's own collection is the whole point of connecting it. The
     * server's own getSimilarSongs2 stands in when it isn't, and both name
     * tracks by this server's ids, so the queue needs no translation.
     */
    suspend fun radio(seedTrackId: String, limit: Int = 30): List<Song> {
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        audiomuse()?.let { muse ->
            runCatching {
                muse.similarTracks(seedTrackId, limit = limit)
                    .mapNotNull { track -> track.rowAsSong(subsonic, key) }
            }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return runCatching {
            subsonic.similarSongs(seedTrackId, count = limit).map { row ->
                SubsonicSongs.songOf(row, key, subsonic)
            }
        }.getOrDefault(emptyList())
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
     * mood, each opening as a mix page. Null when AudioMuse isn't
     * configured, and the server's genres answer then.
     */
    suspend fun audiomuseMoods(): List<MoodGenre>? {
        val subsonic = client() ?: return null
        val key = serverKey(subsonic)
        val muse = audiomuse() ?: return null
        return runCatching {
            val day = LocalDate.now().toEpochDay()
            coroutineScope {
                LIBRARY_MOODS.mapIndexed { moodIndex, mood ->
                    async {
                        // The tile's mix turns with the day, like the Radio
                        // page's: same label, a different reading of it.
                        val variant = (moodIndex + day).mod(mood.queries.size)
                        val query = mood.queries[variant]
                        val spec = "clap:$query@${(day + moodIndex).mod(97)}"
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
    suspend fun explore(): Result<List<MoodGenreSection>> = runCatching {
        val subsonic = client() ?: return@runCatching emptyList()
        val key = serverKey(subsonic)
        coroutineScope {
            val moods = async { runCatching { audiomuseMoods() }.getOrNull().orEmpty() }
            val genres = async { moodsAndGenres().getOrDefault(emptyList()).flatMap { it.items } }
            awaitAll(moods, genres)
            val withCovers = genres.await().take(EXPLORE_GENRES).map { genre ->
                async {
                    val cover = runCatching { subsonic.songsByGenre(genre.title, count = 4) }
                        .getOrDefault(emptyList())
                        .firstNotNullOfOrNull { row ->
                            row.coverArt?.let { subsonic.coverArtUrl(it) }
                                ?: row.parent?.let { subsonic.coverArtUrl(it) }
                                ?: row.albumId?.let { subsonic.coverArtUrl(it) }
                        }
                    genre.copy(thumbnailUrl = cover)
                }
            }.awaitAll()
            buildList {
                moods.await().takeIf { it.isNotEmpty() }?.let { add(MoodGenreSection(title = "Moods", items = it)) }
                if (withCovers.isNotEmpty()) add(MoodGenreSection(title = "Genres", items = withCovers))
            }
        }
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

    /** Whether it names one of the day's AI-made playlists. */
    fun isAiMix(browseId: String): Boolean =
        SubsonicSongs.mixOf(browseId)?.second?.startsWith("ai:") == true

    /**
     * Writes an AI-made playlist into the listener's server, as a real
     * playlist under the name the model gave it — the thing to do when a
     * day's generation was a keeper, since the shelf regenerates tomorrow.
     */
    suspend fun saveAiPlaylistToServer(browseId: String): Boolean {
        val (label, spec) = SubsonicSongs.mixOf(browseId) ?: return false
        if (!spec.startsWith("ai:")) return false
        val parts = spec.removePrefix("ai:").split(':')
        val day = parts.getOrNull(0)?.toLongOrNull() ?: return false
        val index = parts.getOrNull(1)?.toIntOrNull() ?: return false
        val playlist = SubsonicLibraryCache.aiPlaylistsOf(day).firstOrNull { it.index == index }
            ?: return false
        val subsonic = client() ?: return false
        return runCatching {
            subsonic.createPlaylist(label, playlist.songs.map { it.id }) != null
        }.onFailure { TrackLog.w(TAG, "saving \"$label\" failed: ${it.message}") }
            .getOrDefault(false)
    }

    /**
     * How AudioMuse is asked for a Find Your Mood station. Apple's moods
     * are its vocabulary — "Feeling Blue" is a mood, not a colour — so each
     * is put in the words a text search understands.
     */
    fun moodQuery(mood: TopPickMood): String = when (mood) {
        TopPickMood.ENERGY -> LIBRARY_MOODS[0].queries[0]
        TopPickMood.RELAX -> LIBRARY_MOODS[1].queries[0]
        TopPickMood.FEEL_GOOD -> LIBRARY_MOODS[2].queries[0]
        TopPickMood.PARTY, TopPickMood.SOCIAL, TopPickMood.WEEKEND -> LIBRARY_MOODS[3].queries[0]
        TopPickMood.FEELING_BLUE, TopPickMood.HEARTBREAK -> LIBRARY_MOODS[4].queries[0]
        TopPickMood.FOCUS, TopPickMood.WORK -> LIBRARY_MOODS[5].queries[0]
        TopPickMood.FITNESS, TopPickMood.SPORTS, TopPickMood.MOTIVATION -> "energetic workout songs"
        TopPickMood.CHILL, TopPickMood.ALONE_TIME, TopPickMood.HOME, TopPickMood.EVENING -> "chill laid-back songs"
        TopPickMood.SLEEP, TopPickMood.WELLBEING -> "calm peaceful ambient songs"
        TopPickMood.LOVE -> "romantic love songs"
        TopPickMood.COMMUTING -> "upbeat driving songs"
        TopPickMood.MORNING -> "happy morning songs"
        TopPickMood.GAMING -> "energetic electronic songs"
        TopPickMood.SUMMERTIME, TopPickMood.HOLIDAY -> "happy summery songs"
        TopPickMood.OUTDOORS -> "adventurous upbeat songs"
        TopPickMood.AFTER_HOURS, TopPickMood.EATING_COOKING -> "smooth jazzy songs"
    }

    /** The mood a Mood for You card carries, by the hour — as Apple Music's does. */
    fun moodForHour(hour: Int): TopPickMood = when (hour) {
        in 6..11 -> TopPickMood.MORNING
        in 12..16 -> TopPickMood.FEEL_GOOD
        in 17..20 -> TopPickMood.ENERGY
        else -> TopPickMood.RELAX
    }

    /**
     * The tracks behind a mix, in the order the mix was asked for.
     *
     * A mix names its tracks by a spec rather than holding them, so a card
     * costs nothing until it is tapped and its queue is fetched then. Empty
     * for anything that isn't a mix or when the server can't be reached.
     */
    suspend fun mixSongs(browseId: String): List<Song> {
        val (_, spec) = SubsonicSongs.mixOf(browseId) ?: return emptyList()
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        return runCatching { mixSongs(spec, subsonic, key) }
            .onFailure { TrackLog.w(TAG, "mix $spec failed", it) }
            .getOrDefault(emptyList())
    }

    private suspend fun mixSongs(spec: String, subsonic: SubsonicClient, key: String): List<Song> {
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        return coroutineScope {
            val row: (SubsonicSong) -> Song = { SubsonicSongs.songOf(it, key, subsonic) }
            // AudioMuse names tracks by id only, so each is looked up; in
            // parallel, since a mix is asked for as a queue to play now.
            suspend fun muse(block: suspend AudioMuseClient.() -> List<AudioMuseTrack>): List<Song> {
                val client = audiomuse() ?: return emptyList()
                val tracks = client.block()
                val songs = tracks
                    .map { track -> async { runCatching { track.rowAsSong(subsonic, key) }.getOrNull() } }
                    .awaitAll()
                    .filterNotNull()
                return songs
            }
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

                spec.startsWith("clap:") -> {
                    // "clap:<query>@<n>": the number is the mix's rotation.
                    // A rotation that only re-read the same CLAP answer left
                    // the mix the same songs in a new order — the search is
                    // deterministic and the day's turn bought nothing. So the
                    // pool is read deeper than the page shows and the
                    // rotation picks a window out of it: a different cast of
                    // songs each day, still the answer's best first within
                    // the day — CLAP's ranking is kept, not shuffled.
                    val body = spec.removePrefix("clap:")
                    val query = body.substringBeforeLast('@')
                    val rotation = body.substringAfterLast('@', "").toLongOrNull() ?: 0L
                    muse { searchByText(query, limit = MIX_ROWS * 2) }
                        .let { rows ->
                            val window = (rows.size - MIX_ROWS).coerceAtLeast(0)
                            val off = if (window == 0) 0 else (rotation % (window + 1)).toInt()
                            rows.drop(off).take(MIX_ROWS)
                        }
                }

                spec.startsWith("artists:") -> {
                    val ids = spec.removePrefix("artists:").split(',').filter { it.isNotBlank() }
                    when {
                        ids.isEmpty() -> runCatching { subsonic.starred().map(row) }.getOrDefault(emptyList())
                        else -> muse { alchemy(addArtistIds = ids, n = MIX_ROWS) }
                    }
                }

                spec.startsWith("artist:") ->
                    muse { alchemy(addArtistIds = listOf(artistId), n = MIX_ROWS) }
                        // With no AudioMuse the artist's own catalogue is the mix;
                        // offline, the copy of it the cache holds.
                        .ifEmpty { songsOfThisArtist().shuffled().take(MIX_ROWS) }
                        .ifEmpty {
                            SubsonicLibraryCache.cachedSongs()
                                .filter { it.artistId == artistId }
                                .shuffled()
                                .take(MIX_ROWS)
                                .map(row)
                        }

                spec == "starred" -> runCatching { subsonic.starred().map(row) }
                    .getOrDefault(emptyList())
                    .ifEmpty { SubsonicLibraryCache.cachedStarred().map(row) }

                spec.startsWith("albums:") -> {
                    val type = spec.removePrefix("albums:")
                    val albums = runCatching { subsonic.albums(type = type, size = ALBUMS_PER_MIX) }
                        .getOrDefault(emptyList())
                        .ifEmpty { SubsonicLibraryCache.albumsAsListed(type, ALBUMS_PER_MIX) }
                    albums.map { album ->
                        async { runCatching { subsonic.album(album.id)?.song.orEmpty() }.getOrDefault(emptyList()) }
                    }.awaitAll().flatten().map(row).take(MIX_ROWS)
                }

                spec.startsWith("year:") -> {
                    val (from, to) = spec.removePrefix("year:").split(':').map { it.toIntOrNull() ?: 0 }
                    val albums = runCatching { subsonic.albumsByYear(from, to, size = ALBUMS_PER_MIX) }
                        .getOrDefault(emptyList())
                        .ifEmpty { SubsonicLibraryCache.albumsByYear(from, to, ALBUMS_PER_MIX) }
                    albums.map { album ->
                        async { runCatching { subsonic.album(album.id)?.song.orEmpty() }.getOrDefault(emptyList()) }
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
            .ifEmpty { SubsonicLibraryCache.albumsAsListed(type, size) }

    private suspend fun starredListed(subsonic: SubsonicClient): List<SubsonicSong> =
        runCatching { subsonic.starred() }.getOrDefault(emptyList())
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
        return runCatching {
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
                    add(mix("My Supermix", "Your artists, blended by AudioMuse", cover(artists.firstOrNull()), "My Supermix", supermix))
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
    }

    /**
     * The mood mixes, three per mood: its flagship and the two behind it.
     * Named as the Radio page already reads them ("<Mood> Supermix",
     * "<Mood> Mix 1"), so they land in a row of their own under their mood.
     */
    private suspend fun moodMixCards(subsonic: SubsonicClient, key: String, seed: Long = 0): List<KeyedMix> =
        runCatching {
            coroutineScope {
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
                            val spec = "clap:$query@${(seed + index).mod(97)}"
                            val cover = audiomuse()
                                ?.searchByText(query, limit = 1)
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
        }.getOrDefault(emptyList())

    /**
     * The Top Picks row, as the library can fill it: its newest additions,
     * stations built on the artists played most, and the mixes behind the
     * Radio page's tiles. A release opens its page; everything else starts
     * a station of the library's own tracks — see [mixSongs].
     */
    suspend fun topPicks(seed: Long = 0): List<TopPick> {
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
                    .map { mood ->
                        TopPick(
                            kind = TopPickKind.MOOD,
                            mood = mood,
                            browseId = mix(mood.name.lowercase().replace('_', ' '), "clap:${moodQuery(mood)}"),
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
                    listOf(station(TopPickKind.DISCOVERY_STATION, "Discover Mix", "random")),
                )
                // Kept for the next open: the shelf reads it before the server
                // is asked, whatever rotation named it.
                SubsonicLibraryCache.storeTopPicks(dealt)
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
    private const val MIX_ROWS = 40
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
     * Stars or unstars one of this library's own tracks, on the server it came
     * from. Answers whether the server took it — the heart on a row paints
     * straight from this, and LikeState keeps it painted until the library
     * refetches.
     */
    suspend fun toggleStar(videoId: String, likedNow: Boolean): Boolean {
        val (source, trackId) = sourceOf(videoId) ?: return false
        val subsonic = source.client() ?: return false
        return runCatching {
            if (likedNow) subsonic.star(listOf(trackId)) else subsonic.unstar(listOf(trackId))
            TrackLog.d(TAG, "${if (likedNow) "starred" else "unstarred"} $trackId on the server")
            true
        }.onFailure {
            TrackLog.w(TAG, "${if (likedNow) "star" else "unstar"} of $trackId failed: ${it.message}")
        }.getOrDefault(false)
    }

    /**
     * The library's own facts about one track: play count, release year,
     * genre — the Song Info a server can answer that YouTube cannot.
     */
    suspend fun songInfo(videoId: String): SongFacts? {
        val (source, trackId) = sourceOf(videoId) ?: return null
        val subsonic = source.client() ?: return null
        return runCatching {
            val row = subsonic.call("getSong.view", listOf("id" to trackId)).song ?: return@runCatching null
            SongFacts(
                album = row.album,
                playCount = row.playCount ?: 0L,
                starred = row.starred != null,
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
     * the server to MP3 — for a reader that has to decode whatever the
     * library holds, where a FLAC or an exotic codec would not be guaranteed
     * to. The lyrics share video cuts its audio from this, as playback's own
     * stream comes from the same place.
     */
    suspend fun shareStreamUrl(videoId: String): String? {
        val (source, trackId) = sourceOf(videoId) ?: return null
        val subsonic = source.client() ?: return null
        return runCatching { subsonic.streamUrl(trackId, SHARE_KBPS, "mp3") }.getOrNull()
    }

    /**
     * The album and artist pages one of this library's tracks belongs to, as
     * the row the server holds for it — the same answer [toggleStar]'s row
     * gives, for a track that reached the screen without them. A row off a
     * home shelf carries only its id; this is what lets its menu open the
     * album and the artist, where YouTube's watch page answered before.
     */
    suspend fun trackLinks(videoId: String): Song? {
        val (source, trackId) = sourceOf(videoId) ?: return null
        val subsonic = source.client() ?: return null
        return runCatching {
            val row = subsonic.call("getSong.view", listOf("id" to trackId)).song
                ?: return@runCatching null
            SubsonicSongs.songOf(row, source.config.id, subsonic)
        }.getOrNull()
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
     * the media server's own item id, so the row is looked up fresh — its
     * title and artist are the analysis' own copy, which can differ from
     * the library's, and the queue should carry the library's.
     */
    private suspend fun AudioMuseTrack.rowAsSong(
        subsonic: SubsonicClient,
        key: String,
    ): Song? = runCatching {
        subsonic.call("getSong.view", listOf("id" to itemId)).song
            ?.let { row -> SubsonicSongs.songOf(row, key, subsonic) }
    }.getOrNull()

    private fun playlistSubtitle(playlist: SubsonicPlaylist): String =
        "${playlist.songCount} ${if (playlist.songCount == 1) "song" else "songs"}" +
            playlist.owner?.let { " · $it" }.orEmpty()

    private fun playlistSubtitle(playlist: SubsonicPlaylistWithInfo): String =
        "${playlist.songCount} ${if (playlist.songCount == 1) "song" else "songs"}" +
            playlist.owner?.let { " · $it" }.orEmpty()

    /** Cover art big enough for a page header. */
    private const val HEADER_ART = 600
}
