package com.spacemusic.data.subsonic

import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import com.spacemusic.data.Favorites
import com.spacemusic.data.OfflinePlaylists
import com.spacemusic.data.ai.SongReader
import com.spacemusic.data.model.SearchFilter
import com.spacemusic.data.scrobbling.HistoryImport
import com.spacemusic.data.scrobbling.LastFM
import com.spacemusic.data.scrobbling.PlayLedger
import com.spacemusic.data.scrobbling.ScrobbleHistoryImporter
import com.spacemusic.data.stats.ListeningStats
import com.spacemusic.fakePreferences
import com.spacemusic.data.model.SearchResult
import com.spacemusic.data.model.Song
import com.spacemusic.data.model.TopPickMood
import com.spacemusic.data.model.UiState
import com.spacemusic.data.settings.AiPlace
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.sources.SourceConfig
import com.spacemusic.data.sources.SourceKind
import com.spacemusic.data.sources.SourceRegistry
import com.spacemusic.data.sources.SubsonicPasswords
import com.spacemusic.data.sources.SubsonicSource
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The library without its server: synced from a real HTTP server, which is
 * then taken away — between launches, or halfway through a sync.
 */
class OfflineLibraryTest {

    @get:Rule val temporary = TemporaryFolder()

    private data class Album(val id: String, val name: String, val artist: String, val songs: List<String>)

    private lateinit var server: MockWebServer
    private lateinit var folder: File
    private lateinit var source: SubsonicSource

    private val original = listOf(
        Album("al1", "Construção", "Chico Buarque", listOf("Deus Lhe Pague", "Cotidiano")),
        Album("al2", "Clube da Esquina", "Milton Nascimento", listOf("Tudo Que Você Podia Ser", "Cais", "Coração de Estudante")),
        Album("al3", "Elis", "Elis Regina", listOf("Águas de Março")),
    )
    @Volatile private var albums = original
    /** Requests this answers false for get a proxy's 503, as from a server gone down behind it. */
    @Volatile private var answers: (RecordedRequest) -> Boolean = { true }
    private val asked = CopyOnWriteArrayList<String>()
    /** The songs the server holds as starred, newest first. */
    @Volatile private var serverStars = listOf("al1-0")
    /** A song the server says it has never heard of. */
    @Volatile private var gone: String? = null
    /** Run between the server reading its starred songs and answering with them. */
    @Volatile private var whileStarredTravels: () -> Unit = {}

    @Before
    fun start() {
        folder = temporary.newFolder("library")
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val id = url.queryParameter("id")
                asked += url.encodedPath.substringAfterLast('/') + (id?.let { ":$it" } ?: "")
                if (!answers(request)) return MockResponse().setResponseCode(503)
                val endpoint = url.encodedPath.substringAfterLast('/')
                if (id != null && (endpoint == "star.view" || endpoint == "unstar.view")) {
                    if (id == gone) {
                        return MockResponse().setBody("""{"subsonic-response":{"status":"failed","error":{"code":70,"message":"not found"}}}""")
                    }
                    serverStars = if (endpoint == "star.view") listOf(id) + (serverStars - id) else serverStars - id
                }
                if ("getCoverArt" in url.encodedPath) {
                    return MockResponse().setHeader("Content-Type", "image/jpeg").setBody(Buffer().writeUtf8("cover $id"))
                }
                return MockResponse().setBody("""{"subsonic-response":{"status":"ok",${payload(url.encodedPath, id, url.queryParameter("offset"))}}}""")
            }
        }
        server.start()
        val config = SourceConfig(
            id = "home", kind = SourceKind.SUBSONIC,
            baseUrl = server.url("/").toString().trimEnd('/'), username = "u",
        )
        SubsonicPasswords.replace(mapOf("home" to "p"))
        source = SubsonicSource(config)
        // Its own way in reads an encrypted store no unit test has.
        SourceRegistry.configs.value = listOf(config)
        SourceRegistry::class.java.getDeclaredField("instances").apply { isAccessible = true }
            .set(SourceRegistry, mapOf("home" to source))
        ServerReach.reset()
        ServerReach.listener = { _, reachable -> SubsonicRepository.serverOnline.value = reachable }
        SubsonicRepository.likedDownloads = { emptyList() }
        launch()
    }

    @After
    fun stop() {
        ServerReach.listener = null
        ServerReach.reset()
        SourceRegistry.configs.value = emptyList()
        SubsonicRepository.serverOnline.value = true
        runCatching { server.shutdown() }
    }

    /** A new process over the same storage. */
    private fun launch() = SubsonicLibraryCache.open(folder)

    private fun goOffline() {
        server.shutdown()
        ServerReach.reset()
    }

    private fun sync(): SubsonicSync.State = runBlocking {
        ServerReach.reset()
        SubsonicSync.fill(source.client()!!)
    }

    private fun songJson(album: Album, index: Int): String =
        """{"id":"${album.id}-$index","title":"${album.songs[index]}","album":"${album.name}","albumId":"${album.id}",""" +
            """"artist":"${album.artist}","artistId":"ar-${album.id}","genre":"MPB","coverArt":"mf-${album.id}-$index","duration":200}"""

    private fun albumJson(album: Album, withSongs: Boolean = false): String =
        """{"id":"${album.id}","name":"${album.name}","artist":"${album.artist}","artistId":"ar-${album.id}",""" +
            """"songCount":${album.songs.size},"coverArt":"${album.id}"""" +
            (if (withSongs) ""","song":[${album.songs.indices.joinToString(",") { songJson(album, it) }}]""" else "") + "}"

    private fun artistJson(album: Album) = """{"id":"ar-${album.id}","name":"${album.artist}","albumCount":1}"""

    private fun payload(path: String, id: String?, offset: String?): String = when (path.substringAfterLast('/')) {
        "getArtists.view" -> """"artists":{"index":[{"name":"#","artist":[${albums.joinToString(",", transform = ::artistJson)}]}]}"""
        "getGenres.view" -> """"genres":{"genre":[{"value":"MPB","songCount":6}]}"""
        "getAlbumList2.view" -> """"albumList2":{"album":[${if ((offset ?: "0") == "0") albums.joinToString(",") { albumJson(it) } else ""}]}"""
        "getAlbum.view" -> """"album":${albumJson(albums.first { it.id == id }, withSongs = true)}"""
        "getStarred2.view" -> """"starred2":{"song":[${starredJson()}],"album":[${albumJson(original[0])}],"artist":[${artistJson(original[0])}]}"""
        "getPlaylists.view" -> """"playlists":{"playlist":[{"id":"pl1","name":"Estrada","songCount":2,"changed":"2026-01-01T00:00:00Z"}]}"""
        "getPlaylist.view" -> """"playlist":{"id":"pl1","name":"Estrada","songCount":2,"entry":[${songJson(original[0], 1)},${songJson(original[1], 1)}]}"""
        else -> """"version":"1.16.1""""
    }

    private fun starredJson(): String = serverStars.mapNotNull { id ->
        albums.firstOrNull { it.id == id.substringBefore('-') }?.let { songJson(it, id.substringAfter('-').toInt()) }
    }.joinToString(",").also { whileStarredTravels() }

    private fun packed(trackId: String) = SubsonicSongs.packedId("home", trackId)

    /** Waits for what a tap set going. */
    private suspend fun eventually(what: String, condition: () -> Boolean) {
        repeat(500) {
            if (condition()) return
            delay(10)
        }
        throw AssertionError(what)
    }

    private fun songsOn(browseId: String): List<Song> = runBlocking {
        (SubsonicRepository.detailPage(browseId).getOrThrow().songs as UiState.Success).data
    }

    @Test
    fun `everything synced can be browsed after a relaunch with no server`() = runBlocking {
        assertTrue(sync() is SubsonicSync.State.Succeeded)
        goOffline()
        launch()

        val library = SubsonicRepository.library().getOrThrow()
        assertEquals(listOf("Deus Lhe Pague"), library.likedSongs.map { it.title })
        val shelves = library.shelves.associate { shelf -> shelf.title to shelf.items.map { it.title } }
        assertEquals(listOf("Estrada"), shelves["Playlists"])
        assertEquals(albums.map { it.artist }, shelves["Artists"])
        assertFalse("rows must know the server is away", SubsonicRepository.serverOnline.value)

        for (album in albums) {
            assertEquals(album.songs, songsOn(SubsonicRepository.albumBrowseId(album.id)).map { it.title })
            assertEquals(album.songs, songsOn(SubsonicRepository.artistBrowseId("ar-${album.id}")).map { it.title })
        }
        assertEquals(listOf("Cotidiano", "Cais"), songsOn(SubsonicRepository.playlistBrowseId("pl1")).map { it.title })
        assertEquals(6, songsOn(SubsonicRepository.genreBrowseId("MPB")).size)
        assertEquals(listOf("Estrada"), SubsonicRepository.serverPlaylists().map { it.title })
        assertEquals(2, SubsonicRepository.serverPlaylistSongs("pl1").size)
        assertEquals(listOf("MPB"), SubsonicRepository.moodsAndGenres().getOrThrow().single().items.map { it.title })
        assertEquals(6, SubsonicRepository.mixSongs(SubsonicSongs.mixBrowseId("New", "albums:newest")).size)
    }

    @Test
    fun `an unreachable server never passes for an empty home`() = runBlocking {
        sync()
        goOffline()
        launch()
        assertTrue(SubsonicRepository.home().isFailure)
        assertTrue(SubsonicRepository.homeFromCache()!!.shelves.isNotEmpty())
    }

    @Test
    fun `search works offline, by any word and without its accents`() = runBlocking {
        sync()
        goOffline()
        launch()
        suspend fun songs(query: String) = SubsonicRepository.search(query, SearchFilter.SONGS).getOrThrow()
            .map { (it as SearchResult.Track).song.title }
        assertEquals(listOf("Coração de Estudante"), songs("coracao"))
        assertEquals(listOf("Águas de Março"), songs("elis marco"))
        assertEquals(listOf("Cais"), songs("Cais"))
        assertEquals(emptyList<String>(), songs("beatles"))
        assertEquals(1, SubsonicRepository.search("construcao", SearchFilter.ALBUMS).getOrThrow().size)
    }

    @Test
    fun `opening the library offline does not erase the stars`() = runBlocking {
        sync()
        goOffline()
        repeat(2) {
            launch()
            SubsonicRepository.library()
        }
        launch()
        SubsonicLibraryCache.ensureLoaded()
        assertTrue(SubsonicLibraryCache.isTrackStarred("al1-0"))
        assertTrue(SubsonicLibraryCache.isAlbumStarred("al1"))
        assertTrue(SubsonicLibraryCache.isArtistStarred("ar-al1"))
    }

    @Test
    fun `a downloaded song has the star the server gave it`() = runBlocking {
        sync()
        val saved = Song(packed("al1-0"), "Deus Lhe Pague", "Chico Buarque", null, localUri = "content://saved/1")
        assertTrue(Favorites.isFavorite(saved))
        assertTrue(Favorites.isFavorite(saved.copy(localUri = null)))
        assertFalse(Favorites.isFavorite(saved.copy(videoId = packed("al1-1"))))

        // Taken and given back on the download: it is the server that hears.
        Favorites.toggle(saved)
        eventually("the star was never taken from the server") { serverStars.isEmpty() }
        assertFalse(Favorites.isFavorite(saved.copy(localUri = null)))
        Favorites.toggle(saved)
        eventually("the star never reached the server") { serverStars == listOf("al1-0") }
        assertTrue(Favorites.isFavorite(saved))
        assertTrue(OfflinePlaylists.liked.value.isEmpty())
    }

    @Test
    fun `reading the starred songs for the downloads shows the star at once`() = runBlocking {
        sync()
        serverStars = listOf("al2-1", "al1-0")
        SubsonicRepository.refreshStarred(source.client()!!)
        assertTrue(SubsonicRepository.isTrackStarred(packed("al2-1")))
        launch()
        SubsonicLibraryCache.ensureLoaded()
        assertTrue("kept for the next launch", SubsonicRepository.isTrackStarred(packed("al2-1")))
    }

    @Test
    fun `a star given with the server away is kept and sent when it is back`() = runBlocking {
        sync()
        answers = { false }
        SubsonicRepository.markStar(packed("al3-0"), true)
        SubsonicRepository.markStar(packed("al1-0"), false)
        SubsonicRepository.sendStars()
        assertEquals(listOf("al1-0"), serverStars)

        launch()
        SubsonicLibraryCache.ensureLoaded()
        assertTrue(SubsonicRepository.isTrackStarred(packed("al3-0")))
        assertFalse(SubsonicRepository.isTrackStarred(packed("al1-0")))
        assertEquals(listOf("al3-0"), SubsonicLibraryCache.cachedStarred().map { it.id })

        answers = { true }
        ServerReach.reset()
        // The server's list, read before it has been told, does not undo them.
        SubsonicRepository.refreshStarred(source.client()!!)
        assertEquals(setOf("al3-0"), SubsonicLibraryCache.starredTracks.value)
        SubsonicRepository.sendStars()
        assertEquals(listOf("al3-0"), serverStars)
        assertTrue(SubsonicLibraryCache.pendingStars().isEmpty())
        SubsonicRepository.refreshStarred(source.client()!!)
        assertEquals(setOf("al3-0"), SubsonicLibraryCache.starredTracks.value)
    }

    @Test
    fun `a list already on its way does not put out a star given meanwhile`() = runBlocking {
        sync()
        whileStarredTravels = {
            whileStarredTravels = {}
            runBlocking {
                SubsonicRepository.markStar(packed("al2-0"), true)
                SubsonicRepository.sendStars()
            }
        }
        SubsonicRepository.refreshStarred(source.client()!!)
        assertEquals(setOf("al2-0", "al1-0"), SubsonicLibraryCache.starredTracks.value)
        // Taken away elsewhere since, it goes: this device's tap is settled.
        delay(5)
        serverStars = listOf("al1-0")
        SubsonicRepository.refreshStarred(source.client()!!)
        assertEquals(setOf("al1-0"), SubsonicLibraryCache.starredTracks.value)
    }

    @Test
    fun `a star the server refuses goes back to what it was`() = runBlocking {
        sync()
        gone = "al2-0"
        SubsonicRepository.markStar(packed("al2-0"), true)
        assertTrue(SubsonicRepository.isTrackStarred(packed("al2-0")))
        SubsonicRepository.sendStars()
        assertFalse(SubsonicRepository.isTrackStarred(packed("al2-0")))
        assertTrue(SubsonicLibraryCache.pendingStars().isEmpty())
    }

    @Test
    fun `a server that lost its music does not take the stars with it`() = runBlocking {
        sync()
        albums = emptyList()
        assertTrue(runCatching { SubsonicRepository.refreshStarred(source.client()!!) }.isFailure)
        assertTrue(SubsonicRepository.isTrackStarred(packed("al1-0")))
        // The last star taken away elsewhere is another matter.
        albums = original
        serverStars = emptyList()
        SubsonicRepository.refreshStarred(source.client()!!)
        assertFalse(SubsonicRepository.isTrackStarred(packed("al1-0")))
    }

    @Test
    fun `a song replaced on the server keeps its star`() = runBlocking {
        serverStars = listOf("al2-1", "al1-0")
        sync()
        // A better copy of the album: the same songs, all new to the server.
        albums = listOf(original[0].copy(id = "new1", artist = "Chico Buarque feat. MPB4"), original[1], original[2])
        serverStars = listOf("al2-1")
        assertTrue(sync() is SubsonicSync.State.Succeeded)
        assertEquals(setOf("new1-0", "al2-1"), serverStars.toSet())
        assertTrue(Favorites.isFavorite(packed("new1-0"), null))
        assertFalse(Favorites.isFavorite(packed("new1-1"), null))

        // The copy downloaded before goes by the old id, and is the same song.
        val saved = Song(packed("al1-0"), "Deus Lhe Pague", "Chico Buarque", null, localUri = "content://saved/1")
        launch()
        SubsonicLibraryCache.ensureLoaded()
        assertTrue(Favorites.isFavorite(saved))
        Favorites.toggle(saved)
        eventually("the star was not taken off the new copy") { serverStars == listOf("al2-1") }
        assertFalse(Favorites.isFavorite(saved))
        // Taken off for good: the next sync does not hand it on again.
        sync()
        assertEquals(listOf("al2-1"), serverStars)
        assertFalse(Favorites.isFavorite(saved))
    }

    @Test
    fun `a star taken away in another player is not given back`() = runBlocking {
        serverStars = listOf("al2-1", "al1-0")
        sync()
        serverStars = listOf("al2-1")
        sync()
        assertEquals(listOf("al2-1"), serverStars)
        assertEquals(setOf("al2-1"), SubsonicLibraryCache.starredTracks.value)
    }

    @Test
    fun `a downloaded favorite the server no longer has keeps its star on the device`() = runBlocking {
        serverStars = listOf("al2-1", "al1-0")
        sync()
        albums = original.drop(1)
        serverStars = listOf("al2-1")
        sync()
        val saved = Song(packed("al1-0"), "Deus Lhe Pague", "Chico Buarque", null, localUri = "content://saved/1")
        assertTrue(Favorites.isFavorite(saved))
        Favorites.toggle(saved)
        eventually("the star stayed") { !Favorites.isFavorite(saved) }
        sync()
        assertFalse(Favorites.isFavorite(saved))
        assertEquals(listOf("al2-1"), serverStars)
        // The album comes back, as itself: the server's word again.
        albums = original
        sync()
        assertFalse(Favorites.isFavorite(saved))
    }

    @Test
    fun `a star lost before is found again by what was downloaded for it`() = runBlocking {
        serverStars = listOf("al2-1")
        SubsonicRepository.likedDownloads = {
            listOf(
                Song(packed("old-9"), "Águas de Março", "Elis Regina", null, albumName = "Elis", localUri = "content://saved/9"),
                // Still in the library and not starred: it was taken off.
                Song(packed("al1-1"), "Cotidiano", "Chico Buarque", null, albumName = "Construção", localUri = "content://saved/2"),
                // The same song on another album is not the one that was starred.
                Song(packed("old-8"), "Cais", "Milton Nascimento", null, albumName = "Ao Vivo", localUri = "content://saved/8"),
            )
        }
        sync()
        assertEquals(setOf("al3-0", "al2-1"), serverStars.toSet())
        assertTrue(Favorites.isFavorite(packed("old-9"), "content://saved/9"))
        assertFalse(Favorites.isFavorite(packed("al1-1"), "content://saved/2"))
    }

    @Test
    fun `one unreadable file costs only what it held`() = runBlocking {
        sync()
        File(folder, "genres.json").writeText("[\"MP")
        File(folder, "songs.json").writeText("[{\"id\":\"al1-")
        launch()
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        assertTrue(SubsonicLibraryCache.hasData())
        assertEquals(1, SubsonicLibraryCache.cachedPlaylists().size)
        // The per-album files stand in for the snapshot.
        assertEquals(6, SubsonicLibraryCache.cachedSongs().size)
    }

    @Test
    fun `a sync the server leaves halfway keeps both the old library and its progress`() = runBlocking {
        sync()
        val syncedAt = SubsonicLibraryCache.lastSyncAt
        albums = albums + Album("al4", "Acabou Chorare", "Novos Baianos", listOf("Preta Pretinha")) +
            Album("al5", "Tropicália", "Vários", listOf("Baby"))
        answers = { request -> "al5" !in request.path!! && "ping" !in request.path!! }
        assertTrue(sync() is SubsonicSync.State.Failed)
        assertEquals("not stamped, so it is still due", syncedAt, SubsonicLibraryCache.lastSyncAt)

        launch()
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        assertEquals(3, SubsonicLibraryCache.cachedAlbums().size)
        assertEquals(1, SubsonicLibraryCache.cachedPlaylists().size)
        assertEquals(1, SubsonicLibraryCache.cachedStarred().size)
        assertEquals(1, SubsonicLibraryCache.songsOfAlbum("al4").size)

        answers = { true }
        asked.clear()
        assertTrue(sync() is SubsonicSync.State.Succeeded)
        assertEquals(8, SubsonicLibraryCache.cachedSongs().size)
        assertFalse("untouched albums are not read again", "getAlbum.view:al1" in asked)
    }

    @Test
    fun `an album the server cannot answer for does not hold up the rest`() = runBlocking {
        answers = { request -> !(("getAlbum.view" in request.path!!) && ("id=al2" in request.path!!)) }
        assertTrue(sync() is SubsonicSync.State.Succeeded)
        assertEquals(3, SubsonicLibraryCache.cachedSongs().size)
        answers = { true }
        sync()
        assertEquals(6, SubsonicLibraryCache.cachedSongs().size)
    }

    @Test
    fun `a sync over an unloaded cache does not shrink it`() = runBlocking {
        sync()
        launch()
        asked.clear()
        sync()
        assertTrue(asked.none { it.startsWith("getAlbum.view") })
        launch()
        SubsonicLibraryCache.ensureSongsLoaded()
        assertEquals(6, SubsonicLibraryCache.cachedSongs().size)
    }

    @Test
    fun `changes on the server arrive and removals leave`() = runBlocking {
        sync()
        albums = listOf(albums[0].copy(songs = albums[0].songs + "Valsinha"), albums[2])
        sync()
        launch()
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        assertEquals(3, SubsonicLibraryCache.songsOfAlbum("al1").size)
        assertTrue(SubsonicLibraryCache.songsOfAlbum("al2").isEmpty())
        assertNull(SubsonicLibraryCache.songById("al2-0"))
        assertEquals(4, SubsonicLibraryCache.cachedSongs().size)
    }

    @Test
    fun `a sync with nothing new asks for each list once and reads no tracks`() = runBlocking {
        SubsonicLibraryCache.storeSmartPlaylists(emptyList())
        sync()
        val stars = SubsonicLibraryCache.starredChanged.value
        asked.clear()
        assertTrue(sync() is SubsonicSync.State.Succeeded)
        assertEquals(
            listOf("getAlbumList2.view", "getArtists.view", "getGenres.view", "getPlaylists.view", "getStarred2.view"),
            asked.sorted(),
        )
        assertEquals("no page is drawn again over it", stars, SubsonicLibraryCache.starredChanged.value)
        launch()
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        assertEquals(6, SubsonicLibraryCache.cachedSongs().size)
        assertEquals(2, SubsonicLibraryCache.songsOfPlaylist("pl1").size)
    }

    @Test
    fun `an empty answer does not erase a library`() = runBlocking {
        sync()
        albums = emptyList()
        assertTrue(sync() is SubsonicSync.State.Failed)
        assertEquals(3, SubsonicLibraryCache.cachedAlbums().size)
        assertEquals(6, SubsonicLibraryCache.cachedSongs().size)
    }

    @Test
    fun `covers are kept, and a track's falls back to its album's`() = runBlocking {
        sync()
        SubsonicCovers.open(temporary.newFolder("covers"))
        val client = source.client()!!
        SubsonicCovers.fill(client, allowed = { false })
        assertNull(SubsonicCovers.find(client.coverArtUrl("al1")))
        SubsonicCovers.fill(client, allowed = { true })
        goOffline()
        assertEquals("cover al1", SubsonicCovers.find(client.coverArtUrl("al1", 600))!!.readText())
        assertNotNull(SubsonicCovers.find(client.coverArtUrl("mf-al1-1")))
        assertNull(SubsonicCovers.find("https://example.com/other.jpg"))
    }

    // ── AudioMuse's mixes ───────────────────────────────────────────────

    /** An AudioMuse that answers every search and blend with the same [ids]. */
    private fun withAudioMuse(ids: () -> List<String>?, block: suspend (MockWebServer) -> Unit) {
        val muse = MockWebServer()
        muse.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val rows = ids() ?: return MockResponse().setResponseCode(500)
                val list = "[${rows.joinToString(",") { """{"item_id":"$it"}""" }}]"
                val bare = "similar_tracks" in request.requestUrl!!.encodedPath
                return MockResponse().setBody(if (bare) list else """{"results":$list}""")
            }
        }
        muse.start()
        AppSettings.audiomuseUrl.value = muse.url("/").toString()
        try {
            runBlocking { block(muse) }
        } finally {
            AppSettings.audiomuseUrl.value = ""
            runCatching { muse.shutdown() }
        }
    }

    private val today = LocalDate.now().toEpochDay()
    private fun moodMix(mood: TopPickMood, day: Long = today) =
        SubsonicSongs.mixBrowseId("Humor", SubsonicRepository.moodSpec(mood, day)!!)

    @Test
    fun `a mood is prepared once, without a request per track, and then plays with no server at all`() {
        sync()
        withAudioMuse({ listOf("al1-0", "al2-1", "al3-0") }) { muse ->
            asked.clear()
            val energy = moodMix(TopPickMood.ENERGY)
            repeat(2) { SubsonicRepository.prepareMixes(listOf(energy)) }
            assertEquals(1, muse.requestCount)
            assertTrue("rows come from the synced library", asked.none { it.startsWith("getSong") })
            assertTrue("preparing is not hearing", SubsonicLibraryCache.servedMixes().isEmpty())

            goOffline()
            muse.shutdown()
            launch()
            val songs = SubsonicRepository.mixSongs(energy)
            assertEquals(setOf("Deus Lhe Pague", "Cais", "Águas de Março"), songs.map { it.title }.toSet())
            assertEquals(1, SubsonicLibraryCache.servedMixes().size)
        }
    }

    @Test
    fun `a mix opens with what its mood has not played lately`() {
        albums = listOf(Album("al1", "Tudo", "Vários", List(100) { "Faixa $it" }))
        sync()
        withAudioMuse({ List(100) { "al1-$it" } }) {
            val first = SubsonicRepository.mixSongs(moodMix(TopPickMood.ENERGY, today - 1)).map { it.videoId }
            val second = SubsonicRepository.mixSongs(moodMix(TopPickMood.ENERGY)).map { it.videoId }
            assertEquals(40, first.toSet().size)
            assertEquals(40, second.toSet().size)
            assertTrue((first intersect second.toSet()).isEmpty())
            assertEquals("the day's cast stands", second, SubsonicRepository.mixSongs(moodMix(TopPickMood.ENERGY)).map { it.videoId })
        }
    }

    @Test
    fun `a stand-in for a silent AudioMuse is not kept as the day's mix`() {
        sync()
        var answer: List<String>? = null
        withAudioMuse({ answer }) {
            val mix = SubsonicSongs.mixBrowseId("Elis & Similar", "artist:ar-al3:Elis Regina")
            assertEquals(listOf("Águas de Março"), SubsonicRepository.mixSongs(mix).map { it.title })
            answer = listOf("al2-1")
            assertEquals(listOf("Cais"), SubsonicRepository.mixSongs(mix).map { it.title })
        }
    }

    @Test
    fun `a mood never asked today falls back on its last cast when offline`() {
        sync()
        withAudioMuse({ listOf("al2-1") }) { muse ->
            assertEquals(listOf("Cais"), SubsonicRepository.mixSongs(moodMix(TopPickMood.RELAX, today - 1)).map { it.title })
            goOffline()
            muse.shutdown()
            assertEquals(listOf("Cais"), SubsonicRepository.mixSongs(moodMix(TopPickMood.RELAX)).map { it.title })
        }
    }

    /** Last.fm as it pages: newest first, and only what was asked for. */
    private fun lastFm(plays: () -> List<Triple<String, String, Long>>) = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val form = request.body.readUtf8().split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
                val size = 2
                val rows = plays().filter { it.third in form.getValue("from").toLong()..form.getValue("to").toLong() }
                    .sortedByDescending { it.third }.chunked(size)
                val page = rows.getOrNull(form.getValue("page").toInt() - 1).orEmpty()
                val tracks = page.joinToString(",") { (artist, title, at) ->
                    """{"artist":{"#text":"$artist"},"name":"$title","date":{"uts":"$at"}}"""
                }
                return MockResponse().setBody("""{"recenttracks":{"track":[$tracks],"@attr":{"totalPages":"${rows.size}"}}}""")
            }
        }
        start()
    }

    @Test
    fun `Last_fm brings the plays of other apps and none twice`() {
        sync()
        val record = temporary.newFolder("listening")
        ListeningStats.open(record)
        PlayLedger.open(fakePreferences(), temporary.newFolder("ledger"))
        ScrobbleHistoryImporter.open(temporary.newFolder("history"))
        val now = System.currentTimeMillis() / 1000
        val chico = SubsonicLibraryCache.cachedSongs().first { it.title == "Cotidiano" }.artist!!
        val milton = SubsonicLibraryCache.cachedSongs().first { it.title == "Cais" }.artist!!
        // Played here a moment ago, and passed on by the server.
        PlayLedger.add(listOf(PlayLedger.Row(now * 1000, chico, "Cotidiano")))
        val history = mutableListOf(
            Triple(milton, "Cais", now - 200L * 86_400),
            Triple(milton, "Cais", now - 40L * 86_400),
            Triple(chico, "Cotidiano", now - 40L * 86_400 + 600),
            Triple(milton, "Cais", now - 7_200),
            Triple(chico, "Cotidiano", now - 5),
        )
        val fm = lastFm { history }
        LastFM.configure(fm.url("/2.0").toString(), "key", "secret", "session")
        AppSettings.lastfmUsername.value = "someone"
        AppSettings.lastfmSessionKey.value = "session"
        fun plays() = runBlocking {
            ListeningStats.exportAll().flatMap { it.tracks }.groupBy { it.title }.mapValues { (_, rows) -> rows.sumOf { it.plays } }
        }
        try {
            runBlocking {
                assertTrue(ScrobbleHistoryImporter.importLastFm())
                assertEquals(mapOf("Cais" to 3, "Cotidiano" to 1), plays())
                assertEquals(ScrobbleHistoryImporter.State.Done("Last.fm", 4), ScrobbleHistoryImporter.state.value)

                assertTrue(ScrobbleHistoryImporter.importLastFm())
                assertEquals("again finds nothing", mapOf("Cais" to 3, "Cotidiano" to 1), plays())

                // One more from elsewhere, and one made offline that arrives late.
                history += Triple(milton, "Cais", now - 60)
                history += Triple(chico, "Cotidiano", now - 2L * 86_400)
                assertTrue(ScrobbleHistoryImporter.importLastFm())
                assertEquals(mapOf("Cais" to 4, "Cotidiano" to 2), plays())

                // The times forgotten, as after a restored backup: its days still tell.
                PlayLedger.restart()
                assertTrue(ScrobbleHistoryImporter.importLastFm())
                assertEquals(mapOf("Cais" to 4, "Cotidiano" to 3), plays())
            }
        } finally {
            AppSettings.lastfmUsername.value = ""
            AppSettings.lastfmSessionKey.value = ""
            fm.shutdown()
        }
    }

    /** ListenBrainz as it pages: the listens nearest after `min_ts`, told newest first. [failing] says which calls it drops. */
    private fun listenBrainz(size: Int, failing: (Int) -> Boolean = { false }, plays: () -> List<Triple<String, String, Long>>) =
        MockWebServer().apply {
            var calls = 0
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (failing(calls++)) return MockResponse().setResponseCode(500).setBody("""{"code":500}""")
                    if (request.path!!.startsWith("/1/validate-token")) return MockResponse().setBody("""{"user_name":"some one"}""")
                    val url = request.requestUrl!!
                    assertEquals("/1/user/some%20one/listens", url.encodedPath)
                    assertNull("both ends at once answers with the oldest", url.queryParameter("max_ts"))
                    val after = url.queryParameter("min_ts")!!.toLong()
                    val listens = plays().filter { it.third > after }.sortedBy { it.third }.take(size).reversed()
                        .joinToString(",") { (artist, title, at) ->
                            """{"listened_at":$at,"track_metadata":{"artist_name":"$artist","track_name":"$title"}}"""
                        }
                    return MockResponse().setBody("""{"payload":{"listens":[$listens]}}""")
                }
            }
            start()
        }

    @Test
    fun `ListenBrainz is read to the end, unasked, and none twice`() {
        sync()
        ListeningStats.open(temporary.newFolder("listening"))
        PlayLedger.open(fakePreferences(), temporary.newFolder("ledger"))
        ScrobbleHistoryImporter.open(temporary.newFolder("history"))
        val now = System.currentTimeMillis() / 1000
        val chico = SubsonicLibraryCache.cachedSongs().first { it.title == "Cotidiano" }.artist!!
        val milton = SubsonicLibraryCache.cachedSongs().first { it.title == "Cais" }.artist!!
        PlayLedger.add(listOf(PlayLedger.Row(now * 1000, chico, "Cotidiano")))
        val history = mutableListOf<Triple<String, String, Long>>()
        // Every third call fails, which is less than an import gives up at.
        val server = listenBrainz(size = 3, failing = { it % 3 == 1 }) { history }
        val (api, pause) = ScrobbleHistoryImporter.listenBrainzApi to ScrobbleHistoryImporter.retryPauseMs
        ScrobbleHistoryImporter.listenBrainzApi = server.url("/1").toString()
        ScrobbleHistoryImporter.retryPauseMs = 1
        AppSettings.listenBrainzToken.value = "token"
        AppSettings.listenBrainzEnabled.value = true
        fun plays() = runBlocking {
            ListeningStats.exportAll().flatMap { it.tracks }.groupBy { it.title }.mapValues { (_, rows) -> rows.sumOf { it.plays } }
        }
        try {
            runBlocking {
                assertEquals(setOf("ListenBrainz"), HistoryImport.services())
                HistoryImport.run()
                assertEquals("an empty account is not one read", 0L, PlayLedger.through("ListenBrainz"))

                // Then given its past: two of a page's edge in the same second.
                val old = now - 300L * 86_400
                history += listOf(
                    Triple(milton, "Cais", old), Triple(milton, "Cais", old + 3_600),
                    Triple(milton, "Cais", old + 7_200), Triple(chico, "Cotidiano", old + 7_200),
                    Triple(milton, "Cais", now - 30L * 86_400), Triple(milton, "Cais", now - 7_200),
                    Triple(chico, "Cotidiano", now - 5),
                )
                HistoryImport.run()
                assertEquals(mapOf("Cais" to 5, "Cotidiano" to 1), plays())
                assertEquals(ScrobbleHistoryImporter.State.Done("ListenBrainz", 6), ScrobbleHistoryImporter.state.value)

                HistoryImport.run()
                assertEquals("again finds nothing", mapOf("Cais" to 5, "Cotidiano" to 1), plays())

                history += Triple(milton, "Cais", now - 60)
                HistoryImport.run()
                assertEquals(mapOf("Cais" to 6, "Cotidiano" to 1), plays())

                AppSettings.listenBrainzAutoImport.value = false
                assertEquals(emptySet<String>(), HistoryImport.services())
            }
        } finally {
            AppSettings.listenBrainzAutoImport.value = true
            AppSettings.listenBrainzEnabled.value = false
            AppSettings.listenBrainzToken.value = ""
            ScrobbleHistoryImporter.listenBrainzApi = api
            ScrobbleHistoryImporter.retryPauseMs = pause
            server.shutdown()
        }
    }

    @Test
    fun `the playlists that make themselves follow the hour, and stand offline`() {
        albums = listOf("metal", "rap", "jazz", "new").flatMap { kind ->
            (0..5).map { Album("$kind$it", "$kind album $it", "$kind band $it", List(6) { song -> "$kind $it $song" }) }
        }
        sync()
        val library = SubsonicLibraryCache.cachedSongs()
        val zone = java.time.ZoneId.systemDefault()
        // A Friday evening, some weeks ago now: nothing here may read the real clock.
        val friday = java.time.LocalDate.now().minusWeeks(4).with(java.time.DayOfWeek.FRIDAY)
        fun at(day: java.time.LocalDate, hour: Int) = day.atTime(hour, 10).atZone(zone).toInstant().toEpochMilli()
        ServerPlays.open(temporary.newFolder("plays"))
        Suggestions.open(temporary.newFolder("suggestions"))
        ListeningStats.open(temporary.newFolder("listening"))
        com.spacemusic.data.stats.ListenLog.open(temporary.newFolder("log"))
        val lists = temporary.newFolder("auto")
        AutoPlaylists.open(lists)
        // All there is to go on at first is the last play the server has of each track.
        val hours = mapOf("metal" to 8, "rap" to 20)
        val plays = library.mapIndexedNotNull { index, song ->
            val kind = hours.keys.firstOrNull { song.id.startsWith(it) } ?: return@mapIndexedNotNull null
            val day = generateSequence(friday.minusDays(1L + index % 14)) { it.minusDays(1) }.first { it.dayOfWeek !in Habits.WEEKEND }
            ServerPlays.Play(song.id, 3, at(day, hours.getValue(kind)))
        }
        ServerPlays.store("home", plays)
        fun List<AutoPlaylists.Made>.of(kind: AutoPlaylists.Kind) = firstOrNull { it.kind == kind }
        fun share(ids: List<String>, kind: String) = ids.count { it.startsWith(kind) }.toDouble() / ids.size
        try {
            runBlocking {
                val evening = AutoPlaylists.current("home", library, at(friday, 20), zone)
                val moment = evening.of(AutoPlaylists.Kind.MOMENT)!!
                assertEquals(DayPart.EVENING, moment.part)
                assertTrue("rap leads a Friday evening: ${moment.ids}", share(moment.ids.take(12), "rap") > 0.7)
                assertFalse("AudioMuse was not asked", moment.widened)
                val week = evening.of(AutoPlaylists.Kind.WEEK)!!
                val since = at(friday.minusDays(6), 0)
                assertTrue(week.ids.isNotEmpty() && week.ids.all { id -> plays.first { it.id == id }.at >= since })
                assertTrue("no artist takes a list over", week.ids.groupBy { it.substringBefore('-') }.values.all { it.size <= 4 })
                assertNull("nothing is known of last year", evening.of(AutoPlaylists.Kind.LAST_YEAR))

                val morning = AutoPlaylists.current("home", library, at(friday, 8), zone).of(AutoPlaylists.Kind.MOMENT)!!
                assertTrue("metal leads its morning: ${morning.ids}", share(morning.ids.take(12), "metal") > 0.7)

                // Asked again it is the one its card showed, after a restart too.
                AutoPlaylists.open(lists)
                assertEquals(moment, AutoPlaylists.current("home", library, at(friday, 21), zone).of(AutoPlaylists.Kind.MOMENT))
                assertEquals(moment.ids, AutoPlaylists.idsOf("home", moment.spec))

                // Once AudioMuse has named what is around its tracks, those not played yet come in.
                withAudioMuse({ library.map { it.id }.filter { it.startsWith("new") } }) { muse ->
                    Suggestions.learnAround(com.spacemusic.data.audiomuse.AudioMuseClient(muse.url("/").toString(), ""), moment.seeds)
                }
                val wider = AutoPlaylists.current("home", library, at(friday, 21), zone).of(AutoPlaylists.Kind.MOMENT)!!
                assertTrue(wider.widened && wider.ids.any { it.startsWith("new") } && share(wider.ids, "new") < 0.4)
                assertEquals(wider.ids.size, wider.ids.toSet().size)
            }
        } finally {
            ServerPlays.open(temporary.newFolder())
            Suggestions.open(temporary.newFolder())
        }
    }

    @Test
    fun `the month is not the week over again`() {
        albums = (0..39).map { Album("m$it", "Album $it", "Band $it", List(4) { song -> "Song $it $song" }) }
        sync()
        val library = SubsonicLibraryCache.cachedSongs()
        val zone = java.time.ZoneId.systemDefault()
        val today = java.time.LocalDate.now().minusMonths(2).withDayOfMonth(26)
        fun at(day: java.time.LocalDate) = day.atTime(15, 0).atZone(zone).toInstant().toEpochMilli()
        ServerPlays.open(temporary.newFolder("plays"))
        ListeningStats.open(temporary.newFolder("listening"))
        com.spacemusic.data.stats.ListenLog.open(temporary.newFolder("log"))
        AutoPlaylists.open(temporary.newFolder("auto"))
        // Every track was last played this month, the older the more often.
        ServerPlays.store("home", library.mapIndexed { index, song -> ServerPlays.Play(song.id, 1L + index / 7, at(today.minusDays(index / 7L))) })
        try {
            runBlocking {
                val made = AutoPlaylists.current("home", library, at(today), zone).associateBy { it.kind }
                val week = made.getValue(AutoPlaylists.Kind.WEEK).ids
                val month = made.getValue(AutoPlaylists.Kind.MONTH).ids
                assertEquals(40, week.size)
                assertEquals(40, month.size)
                assertTrue("shared: ${week.intersect(month.toSet())}", week.intersect(month.toSet()).size < 10)
            }
        } finally {
            ServerPlays.open(temporary.newFolder())
        }
    }

    @Test
    fun `Last_fm keeping its history for Pro is told as that, even unasked`() {
        sync()
        PlayLedger.open(fakePreferences(), temporary.newFolder("ledger"))
        ScrobbleHistoryImporter.open(temporary.newFolder("history"))
        val fm = MockWebServer().apply {
            repeat(2) {
                enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"Pro Required","error":33}"""))
            }
            start()
        }
        LastFM.configure(fm.url("/2.0").toString(), "key", "secret", "session")
        AppSettings.lastfmUsername.value = "someone"
        AppSettings.lastfmSessionKey.value = "session"
        try {
            for (quietly in listOf(false, true)) {
                assertFalse(runBlocking { ScrobbleHistoryImporter.importLastFm(quietly) })
                assertEquals(ScrobbleHistoryImporter.State.NeedsPro("Last.fm"), ScrobbleHistoryImporter.state.value)
            }
        } finally {
            AppSettings.lastfmUsername.value = ""
            AppSettings.lastfmSessionKey.value = ""
            fm.shutdown()
        }
    }

    @Test
    fun `suggestions follow the listening and stand without AudioMuse`() {
        albums = listOf(
            Album("rap", "Rimas", "Tribo", List(30) { "Rima $it" }),
            Album("metal", "Peso", "Banda", List(30) { "Peso $it" }),
        )
        sync()
        ServerPlays.open(temporary.newFolder("plays"))
        Suggestions.open(temporary.newFolder("suggestions"))
        val library = SubsonicLibraryCache.cachedSongs()
        val now = System.currentTimeMillis()
        fun play(id: String, days: Int, count: Long) = ServerPlays.Play(id, count, now - days * 86_400_000L)
        ServerPlays.store("home", List(4) { play("rap-$it", 1, 2) } + List(4) { play("metal-$it", 200, 60) })
        withAudioMuse({ List(30) { "rap-$it" } }) { muse ->
            val client = com.spacemusic.data.audiomuse.AudioMuseClient(muse.url("/").toString(), "")
            val set = Suggestions.current(client, "home", library, listOf("rap-0"), renew = false)!!
            assertTrue("never played, and like what is", set.unheard.isNotEmpty() && set.unheard.none { it == "rap-0" })
            // Switching the AI off somewhere is a reason to work it out again, there and then.
            AppSettings.aiOff.value = setOf(AiPlace.NEW_TO_YOU)
            val plain = Suggestions.current(client, "home", library, listOf("rap-0"), renew = false)!!
            assertEquals(listOf(AiPlace.NEW_TO_YOU), plain.without)
            assertEquals("the day's mixes stay the day's", set.mixes, plain.mixes)
            AppSettings.aiOff.value = setOf(AiPlace.MOODS)
            assertEquals("a switch elsewhere is not", emptyList<AiPlace>(), Suggestions.current(client, "home", library, listOf("rap-0"), renew = false)!!.without)
            AppSettings.aiOff.value = emptySet()
            val kept = Suggestions.latest("home")
            muse.shutdown()
            assertEquals("the kept one answers", kept, Suggestions.current(client, "home", library, listOf("rap-0"), renew = false))
        }
        AppSettings.aiOff.value = emptySet()
        ServerPlays.open(temporary.newFolder())
    }

    @Test
    fun `a reading that is stopped is taken up by the next, however soon that comes`() {
        albums = listOf(Album("rap", "Rimas", "Tribo", List(100) { "Rima $it" }))
        sync()
        val folder = temporary.newFolder("song-reader")
        java.io.RandomAccessFile(File(folder, "embeddinggemma-2-text-270m.litertlm"), "rw").use { it.setLength(SongReader.BYTES) }
        val usual = SongReader.opened
        var read = 0
        val under = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        SongReader.opened = { _, _ ->
            object : SongReader.Model {
                override fun read(text: String): FloatArray {
                    if (++read == 40) {
                        under.countDown()
                        letGo.await(10, TimeUnit.SECONDS)
                    }
                    return FloatArray(768) { (text.hashCode() + it) % 7 - 3f }
                }

                override fun close() = Unit
            }
        }
        try {
            SongReader.openIn(folder)
            val key = runBlocking { SubsonicRepository.libraryKey()!! }
            fun known() = SubsonicLibraryCache.cachedSongs().count { SongReader.vectors(key)?.has(it.id) == true }
            runBlocking {
                val first = launch(Dispatchers.Default) { SongReader.read(1_000) }
                assertTrue(under.await(10, TimeUnit.SECONDS))
                first.cancel()
                val second = async(Dispatchers.Default) { SongReader.read(1_000) }
                delay(100)
                assertTrue("waits for the first to let go", second.isActive)
                letGo.countDown()
                assertEquals("nothing left", false, second.await())
            }
            assertEquals(100, known())

            // Too hot to go on: there is more, and none of it is read.
            SongReader.openIn(temporary.newFolder("another").also { another ->
                java.io.RandomAccessFile(File(another, "embeddinggemma-2-text-270m.litertlm"), "rw").use { it.setLength(SongReader.BYTES) }
            })
            SongReader.onHeat(2)
            assertTrue(runBlocking { SongReader.read(1_000) })
            assertEquals(0, known())
            SongReader.onHeat(1)
            assertEquals(false, runBlocking { SongReader.read(1_000) })
            assertEquals(100, known())
        } finally {
            SongReader.onHeat(0)
            SongReader.opened = usual
            SongReader.openIn(temporary.newFolder())
        }
    }

    @Test
    fun `a reading ends by itself in time, and the next goes on from there`() {
        albums = listOf(Album("rap", "Rimas", "Tribo", List(200) { "Rima $it" }))
        sync()
        val folder = temporary.newFolder("song-reader")
        java.io.RandomAccessFile(File(folder, "embeddinggemma-2-text-270m.litertlm"), "rw").use { it.setLength(SongReader.BYTES) }
        val usual = SongReader.opened
        var pause = 10L
        SongReader.opened = { _, _ ->
            object : SongReader.Model {
                override fun read(text: String): FloatArray {
                    Thread.sleep(pause)
                    return FloatArray(768) { (text.hashCode() + it) % 7 - 3f }
                }

                override fun close() = Unit
            }
        }
        try {
            SongReader.openIn(folder)
            val key = runBlocking { SubsonicRepository.libraryKey()!! }
            fun known() = SubsonicLibraryCache.cachedSongs().count { SongReader.vectors(key)?.has(it.id) == true }
            assertTrue("there is more", runBlocking { SongReader.round(1_000) })
            val first = known()
            assertTrue("$first of 200", first in 1 until 200)
            pause = 0
            assertEquals("nothing left", false, runBlocking { SongReader.round(60_000) })
            assertEquals(200, known())
        } finally {
            SongReader.opened = usual
            SongReader.openIn(temporary.newFolder())
        }
    }

    @Test
    fun `a radio plays on with the server away, from what the device holds`() {
        albums = listOf(
            Album("rap", "Rimas", "Tribo", List(20) { "Rima $it" }),
            Album("metal", "Peso", "Banda", List(20) { "Peso $it" }),
        )
        sync()
        Suggestions.open(temporary.newFolder("suggestions"))
        fun List<Song>.ids() = map { SubsonicSongs.parsePackedId(it.videoId)!!.second }
        val usual = SubsonicRepository.isOnDevice
        try {
            // Only what AudioMuse named, in its order while nothing is known of the listener.
            val named = listOf("rap-0", "rap-9", "metal-2", "rap-4", "rap-1")
            withAudioMuse({ named }) {
                val online = SubsonicRepository.radio("rap-0", limit = 10)
                assertEquals(named - "rap-0", online.ids())
                assertTrue(online.none { it.byAi })
            }
            // The queue's AI switched off: its answer as it came.
            withAudioMuse({ named }) {
                AppSettings.queueAi.value = false
                val plain = SubsonicRepository.radio("rap-0", limit = 10)
                assertEquals(named - "rap-0", plain.ids())
                assertTrue(plain.none { it.byAi })
                AppSettings.queueAi.value = true
            }
            // Nobody set one up: there is still something to play.
            val without = runBlocking { SubsonicRepository.radio("rap-0", limit = 10) }.ids()
            assertTrue("$without", without.size == 10 && "rap-0" !in without)
            SubsonicRepository.serverOnline.value = false
            val held = setOf("rap-3", "rap-5", "metal-1")
            SubsonicRepository.isOnDevice = { SubsonicSongs.parsePackedId(it)!!.second in held }
            // One genre holds the whole of this library.
            assertEquals(held, runBlocking { SubsonicRepository.radio("rap-0") }.ids().toSet())
            SubsonicRepository.isOnDevice = { false }
            assertEquals(emptyList<Song>(), runBlocking { SubsonicRepository.radio("rap-0") })
        } finally {
            SubsonicRepository.isOnDevice = usual
            AppSettings.queueAi.value = true
            SubsonicRepository.serverOnline.value = true
            Suggestions.open(temporary.newFolder())
        }
    }

    @Test
    fun `the server is told of what was listened to and not of what was skipped`() {
        val reports = CopyOnWriteArrayList<Pair<String?, String?>>()
        answers = { request ->
            request.requestUrl!!.takeIf { "scrobble" in it.encodedPath }
                ?.let { reports += it.queryParameter("id") to it.queryParameter("submission") }
            true
        }
        fun song(id: String) = Song(videoId = SubsonicSongs.packedId("home", id), title = id, artist = "", thumbnailUrl = null)
        SubsonicScrobbler.onPlaying(song("al1-0"))
        SubsonicScrobbler.onStopped(song("al1-0"), played = false)
        SubsonicScrobbler.onPlaying(song("al2-1"))
        SubsonicScrobbler.onStopped(song("al2-1"), played = true)
        val until = System.currentTimeMillis() + 5_000
        while (reports.size < 3 && System.currentTimeMillis() < until) Thread.sleep(20)
        Thread.sleep(200)
        assertEquals(listOf<String?>("al2-1"), reports.filter { it.second == "true" }.map { it.first })
        assertEquals(setOf<String?>("al1-0", "al2-1"), reports.filter { it.second == "false" }.map { it.first }.toSet())
    }
}
