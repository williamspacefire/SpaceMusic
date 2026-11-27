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
import com.music.bitchord.data.model.HomeFeed
import com.music.bitchord.data.model.HomeShelf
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
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * The browsable side of the user's Subsonic library: home shelves, artist and
 * album pages, playlists, genres, search, and the recommendations AudioMuse
 * layers over the same library — everything the app's YouTube surfaces have
 * an equivalent of, drawn from the user's own server instead.
 *
 * [SubsonicSource] plays tracks and answers the substitution walk; this
 * repository is what the *screens* read when
 * [CatalogueMode.SUBSONIC][com.music.bitchord.data.settings.CatalogueMode]
 * is chosen. Both share one client per configured server.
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
    suspend fun home(): Result<HomeFeed> = runCatching {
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
                quickPicks(subsonic, key, starred.await(), recent.await())?.let(::add)
                artists(subsonic, recent.await(), frequent.await())?.let(::add)
                playlistShelf(subsonic, playlists.await())?.let(::add)
                albumShelf("Recently played", recent.await(), subsonic)?.let(::add)
                albumShelf("Most played", frequent.await(), subsonic)?.let(::add)
                genreShelf(genres.await())?.let(::add)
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
    suspend fun homeWithAudiomuse(): List<HomeShelf> {
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        val muse = audiomuse() ?: return emptyList()
        return runCatching {
            coroutineScope {
                val mixes = async { moodMixes(muse, subsonic, key) }
                val sounds = async { soundsLike(muse, subsonic, key) }
                awaitAll(mixes, sounds)
                listOfNotNull(mixes.await(), sounds.await())
            }
        }.getOrDefault(emptyList())
    }

    /** "Made for you": one card per AudioMuse mood, each opening as a mix page. */
    private suspend fun moodMixes(
        muse: AudioMuseClient,
        subsonic: SubsonicClient,
        key: String,
    ): HomeShelf? = runCatching {
        coroutineScope {
            val moods = muse.moods().entries
                .map { (mood, _) -> mood.replaceFirstChar(Char::uppercase) }
                .sorted()
                .take(MIX_CARDS)
            val items = moods.map { mood ->
                async {
                    val found = muse.searchByText("$mood songs", limit = 6)
                    ShelfItem(
                        title = "$mood mix",
                        subtitle = "AudioMuse · ${found.size} songs",
                        // The first track's cover stands in for the mix's own.
                        thumbnailUrl = found.firstOrNull()?.rowAsSong(subsonic, key)?.thumbnailUrl,
                        videoId = null,
                        browseId = SubsonicSongs.mixBrowseId("$mood mix", "$mood songs"),
                    )
                }
            }.awaitAll()
            HomeShelf(title = "Made for you", items = items, layout = ShelfLayout.CARDS)
                .takeIf { it.items.isNotEmpty() }
        }
    }.getOrNull()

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
        return HomeShelf(title = "Playlists", items = items).takeIf { items.isNotEmpty() }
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

    private fun genreShelf(genres: List<SubsonicGenre>): HomeShelf? {
        val items = genres
            .filter { it.songCount > 0 }
            .sortedByDescending { it.songCount }
            .take(GENRE_CARDS)
            .map { genre ->
                ShelfItem(
                    title = genre.value,
                    subtitle = "${genre.songCount} songs",
                    thumbnailUrl = null,
                    videoId = null,
                    browseId = genreBrowseId(genre.value),
                )
            }
        return HomeShelf(title = "Genres", items = items, layout = ShelfLayout.CARDS)
            .takeIf { items.isNotEmpty() }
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
    suspend fun detailPage(browseId: String): Result<DetailPage> = runCatching {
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
            browseId.startsWith(MIX_PREFIX) -> mixPage(subsonic, key, browseId)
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

    /** A mix card's page: AudioMuse's answer to the text the card was made from. */
    private suspend fun mixPage(
        subsonic: SubsonicClient,
        key: String,
        browseId: String,
    ): DetailPage {
        val (label, query) = SubsonicSongs.mixOf(browseId)
            ?: throw NoSuchElementException("not a mix: $browseId")
        val muse = audiomuse() ?: throw NoSuchElementException("AudioMuse is not configured")
        val songs = muse.searchByText(query, limit = MIX_PAGE_ROWS)
            .mapNotNull { track -> track.rowAsSong(subsonic, key) }
        return DetailPage(
            browseId = browseId,
            title = label,
            subtitle = "AudioMuse · ${songs.size} songs",
            thumbnailUrl = songs.firstOrNull()?.thumbnailUrl,
            songs = UiState.Success(songs),
            type = BrowseType.PLAYLIST,
        )
    }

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
    private data class ArtistMetadata(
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
    private suspend fun artistMetadata(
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
    suspend fun search(query: String): Result<List<SearchResult>> = runCatching {
        if (query.isBlank()) return@runCatching emptyList()
        val subsonic = client() ?: return@runCatching emptyList()
        val key = serverKey(subsonic)
        val results = subsonic.search(query, songCount = 25, artistCount = 12, albumCount = 12)

        val songs = results.song.map { row ->
            SearchResult.Track(SubsonicSongs.songOf(row, key, subsonic))
        }
        val albums = results.album.map { album ->
            SearchResult.Browse(
                BrowseItem(
                    browseId = albumBrowseId(album.id),
                    title = album.name,
                    subtitle = album.artist,
                    thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it) },
                    type = BrowseType.ALBUM,
                ),
            )
        }
        val artists = results.artist.map { artist ->
            SearchResult.Browse(
                BrowseItem(
                    browseId = artistBrowseId(artist.id),
                    title = artist.name,
                    subtitle = "${artist.albumCount} albums",
                    thumbnailUrl = artist.artistImageUrl
                        ?: artist.coverArt?.let { subsonic.coverArtUrl(it) },
                    type = BrowseType.ARTIST,
                ),
            )
        }
        songs + albums + artists
    }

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
        subsonic.songsByGenre(genre, count = 50)
            .map { row -> SubsonicSongs.songOf(row, key, subsonic) }
    }

    // ── Library ─────────────────────────────────────────────────────────

    /**
     * The library page of the user's server: starred tracks in the liked
     * slot, playlists and artists on the shelves. Same shape as the YouTube
     * library page so the screen consumes either.
     */
    suspend fun library(): Result<LibraryPage> = runCatching {
        val subsonic = client()
            ?: return@runCatching LibraryPage(emptyList(), emptyList(), emptyList())
        val key = serverKey(subsonic)
        coroutineScope {
            val playlists = async<List<SubsonicPlaylist>> { runCatching { subsonic.playlists() }.getOrDefault(emptyList()) }
            val starred = async<List<SubsonicSong>> { runCatching { subsonic.starred() }.getOrDefault(emptyList()) }
            val artists = async<List<SubsonicArtistIndex>> { runCatching { subsonic.artists() }.getOrDefault(emptyList()) }
            awaitAll(playlists, starred, artists)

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
     * The moods AudioMuse found in this library, as explore buttons. Null
     * when AudioMuse isn't configured — the server's genres answer then.
     */
    suspend fun audiomuseMoods(): List<MoodGenre>? {
        val muse = audiomuse() ?: return null
        if (client() == null) return null
        return runCatching {
            muse.moods().entries
                .sortedByDescending { (_, clusters) -> clusters.sumOf { it.nSongs } }
                .map { (mood, clusters) ->
                    MoodGenre(
                        title = mood.replaceFirstChar { it.uppercase() },
                        browseId = moodBrowseId(mood),
                        params = null,
                    )
                }
        }.getOrNull()
    }

    /** The tracks behind one AudioMuse mood, via the chat pipeline. */
    suspend fun moodPlaylist(mood: String, n: Int = 30): List<Song> {
        val subsonic = client() ?: return emptyList()
        val key = serverKey(subsonic)
        val muse = audiomuse() ?: return emptyList()
        return runCatching {
            muse.chatPlaylist("a playlist of $mood songs", n).queryResults
                .mapNotNull { track -> track.rowAsSong(subsonic, key) }
        }.getOrDefault(emptyList())
    }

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
