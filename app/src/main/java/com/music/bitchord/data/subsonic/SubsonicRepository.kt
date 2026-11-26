package com.music.bitchord.data.subsonic

import com.music.bitchord.data.audiomuse.AudioMuseClient
import com.music.bitchord.data.audiomuse.AudioMuseTrack
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.subsonic.SubsonicAlbum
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
     * The home feed of the user's own library: starred tracks, recently
     * added and recently played albums, and their playlists.
     *
     * Shape-compatible with [com.music.bitchord.data.YtMusicRepository.home]
     * so the home screen consumes either without branching.
     */
    suspend fun home(): Result<HomeFeed> = runCatching {
        val subsonic = client()
            ?: return@runCatching HomeFeed(shelves = emptyList(), continuation = null)
        val key = serverKey(subsonic)
        coroutineScope {
            val newest = async<List<SubsonicAlbum>> { runCatching { subsonic.albums(type = "newest", size = 14) }.getOrDefault(emptyList()) }
            val recent = async<List<SubsonicAlbum>> { runCatching { subsonic.albums(type = "recent", size = 14) }.getOrDefault(emptyList()) }
            val playlists = async<List<SubsonicPlaylist>> { runCatching { subsonic.playlists() }.getOrDefault(emptyList()) }
            val starred = async<List<SubsonicSong>> { runCatching { subsonic.starred() }.getOrDefault(emptyList()) }
            awaitAll(newest, recent, playlists, starred)

            val shelves = buildList {
                starred.await().takeIf { it.isNotEmpty() }?.let { songs ->
                    add(
                        HomeShelf(
                            title = "Starred",
                            items = songs.take(10).map { row ->
                                ShelfItem(
                                    title = row.title,
                                    subtitle = row.artist.orEmpty(),
                                    thumbnailUrl = row.coverArt?.let { subsonic.coverArtUrl(it) },
                                    videoId = null,
                                    browseId = null,
                                )
                            },
                            layout = ShelfLayout.LIST,
                        ),
                    )
                }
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
                newest.await().takeIf { it.isNotEmpty() }?.let { albums ->
                    add(
                        HomeShelf(
                            title = "Recently added",
                            items = albums.map { album ->
                                ShelfItem(
                                    title = album.name,
                                    subtitle = album.artist,
                                    thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it) },
                                    videoId = null,
                                    browseId = albumBrowseId(album.id),
                                )
                            },
                        ),
                    )
                }
                recent.await().takeIf { it.isNotEmpty() }?.let { albums ->
                    add(
                        HomeShelf(
                            title = "Recently played",
                            items = albums.map { album ->
                                ShelfItem(
                                    title = album.name,
                                    subtitle = album.artist,
                                    thumbnailUrl = album.coverArt?.let { subsonic.coverArtUrl(it) },
                                    videoId = null,
                                    browseId = albumBrowseId(album.id),
                                )
                            },
                        ),
                    )
                }
            }
            HomeFeed(shelves = shelves, continuation = null)
        }
    }

    // ── Browse pages ─────────────────────────────────────────────────────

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
        // The API has no per-artist song list beyond the albums, so the
        // first album's tracks in release order are the page's song rows —
        // the artist's own catalogue, from where a listener would start.
        val songs = albums.firstOrNull()
            ?.let { first -> subsonic.album(first.id)?.song.orEmpty() }
            .orEmpty()
            .map { row -> SubsonicSongs.songOf(row, key, subsonic) }
        return DetailPage(
            browseId = browseId,
            title = artist.name,
            subtitle = "${artist.albumCount} albums",
            thumbnailUrl = artist.artistImageUrl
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
            description = info?.biography,
        )
    }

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

    /**
     * How a Subsonic entity rides the app's browse ids. Prefixed so the
     * detail router can tell a Subsonic page from a YouTube one, the same
     * way `VL` marks a YouTube playlist.
     */
    const val ALBUM_PREFIX = "ndal:"
    const val ARTIST_PREFIX = "ndar:"
    const val PLAYLIST_PREFIX = "ndpl:"
    const val GENRE_PREFIX = "ndgn:"
    const val MOOD_PREFIX = "ndmo:"

    fun albumBrowseId(id: String) = ALBUM_PREFIX + id
    fun artistBrowseId(id: String) = ARTIST_PREFIX + id
    fun playlistBrowseId(id: String) = PLAYLIST_PREFIX + id
    fun genreBrowseId(genre: String) = GENRE_PREFIX + genre
    fun moodBrowseId(mood: String) = MOOD_PREFIX + mood

    /** Whether a browse id names something this repository can open. */
    fun isSubsonicBrowseId(browseId: String): Boolean =
        browseId.startsWith(ALBUM_PREFIX) ||
            browseId.startsWith(ARTIST_PREFIX) ||
            browseId.startsWith(PLAYLIST_PREFIX) ||
            browseId.startsWith(GENRE_PREFIX) ||
            browseId.startsWith(MOOD_PREFIX)

    /** The `(serverKey, entity id)` a browse id carries, or null. */
    fun entityOf(browseId: String): String? = when {
        browseId.startsWith(ALBUM_PREFIX) -> browseId.removePrefix(ALBUM_PREFIX)
        browseId.startsWith(ARTIST_PREFIX) -> browseId.removePrefix(ARTIST_PREFIX)
        browseId.startsWith(PLAYLIST_PREFIX) -> browseId.removePrefix(PLAYLIST_PREFIX)
        browseId.startsWith(GENRE_PREFIX) -> browseId.removePrefix(GENRE_PREFIX)
        browseId.startsWith(MOOD_PREFIX) -> browseId.removePrefix(MOOD_PREFIX)
        else -> null
    }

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
