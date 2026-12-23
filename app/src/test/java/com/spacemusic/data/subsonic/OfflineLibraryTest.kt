package com.spacemusic.data.subsonic

import com.spacemusic.data.model.SearchFilter
import com.spacemusic.data.model.SearchResult
import com.spacemusic.data.model.Song
import com.spacemusic.data.model.TopPickMood
import com.spacemusic.data.model.UiState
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
        "getStarred2.view" -> """"starred2":{"song":[${songJson(albums[0], 0)}],"album":[${albumJson(albums[0])}],"artist":[${artistJson(albums[0])}]}"""
        "getPlaylists.view" -> """"playlists":{"playlist":[{"id":"pl1","name":"Estrada","songCount":2}]}"""
        "getPlaylist.view" -> """"playlist":{"id":"pl1","name":"Estrada","songCount":2,"entry":[${songJson(original[0], 1)},${songJson(original[1], 1)}]}"""
        else -> """"version":"1.16.1""""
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
                return MockResponse().setBody("""{"results":[${rows.joinToString(",") { """{"item_id":"$it"}""" }}]}""")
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
}
