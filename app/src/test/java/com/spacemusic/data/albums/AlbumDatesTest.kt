package com.spacemusic.data.albums

import com.spacemusic.data.navidrome.NavidromeAlbum
import com.spacemusic.data.navidrome.NavidromeException
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicDate
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList

class AlbumDatesTest {

    @get:Rule val temporary = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var file: File
    private val asked = CopyOnWriteArrayList<String>()
    private val answers = HashMap<String, String>()
    private val elsewhere = MusicBrainz.base

    @Before
    fun start() {
        file = File(temporary.root, "dates.json")
        AlbumDates.open(file)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath.removePrefix("/ws/2/")
                asked += path
                val body = answers[path] ?: return MockResponse().setResponseCode(404)
                return if (body == "busy") MockResponse().setResponseCode(503) else MockResponse().setBody(body)
            }
        }
        server.start()
        MusicBrainz.base = server.url("/").toString().trimEnd('/')
        MusicBrainz.busyMs = 1L
    }

    @After
    fun stop() {
        MusicBrainz.base = elsewhere
        MusicBrainz.busyMs = 2_000L
        server.shutdown()
    }

    private fun album(id: String = "al", name: String = "Nevermind", year: Int? = 1991, original: SubsonicDate? = null, edition: SubsonicDate? = null) =
        SubsonicAlbum(id = id, name = name, artist = "Nirvana", year = year, originalReleaseDate = original, releaseDate = edition)

    private fun group(id: String, title: String, first: String, artist: String = "Nirvana") =
        """{"id":"$id","title":"$title","first-release-date":"$first","artist-credit":[{"name":"$artist"}]}"""

    @Test
    fun `the day the tags give is the album's, and nobody is asked`() = runBlocking {
        val tagged = album(original = SubsonicDate(1991, 9, 24), edition = SubsonicDate(2011, 9, 27))
        assertEquals(LocalDate.of(1991, 9, 24), AlbumDates.dayOf(tagged))
        assertEquals(0, AlbumDates.fill(listOf(tagged), 10) { error("asked") })
        // A reissue's own day is not the album's when the tags say there was an earlier one.
        assertNull(AlbumDates.dayOf(album(original = SubsonicDate(1991), edition = SubsonicDate(2011, 9, 27))))
        assertEquals(LocalDate.of(1991, 9, 24), AlbumDates.dayOf(album(edition = SubsonicDate(1991, 9, 24))))
    }

    @Test
    fun `an album known to MusicBrainz takes the day of its first edition, kept for the next launch`() = runBlocking {
        answers["release-group/rg"] = group("rg", "Nevermind", "1991-09-24")
        AlbumDates.fill(listOf(album(year = 2011)), 10) { NavidromeAlbum(it, date = "2011-09-27", mbzReleaseGroupId = "rg") }
        AlbumDates.open(file)
        assertEquals(LocalDate.of(1991, 9, 24), AlbumDates.dayOf(album(year = 2011)))
        assertEquals("rg", AlbumDates.groupOf("al"))
        assertFalse(AlbumDates.wants(album()))
    }

    @Test
    fun `by name it has to be that very album, of that year`() = runBlocking {
        fun hits(vararg groups: String) { answers["release-group"] = """{"release-groups":[${groups.joinToString()}]}""" }
        hits(group("live", "Nevermind Live", "1992-01-01"), group("other", "Nevermind", "1991-05-05", "Someone Else"), group("rg", "Nevermind", "1991-09-24"))
        AlbumDates.fill(listOf(album("right", "Nevermind (Deluxe Edition)")), 1) { null }
        assertEquals(LocalDate.of(1991, 9, 24), AlbumDates.dayOf(album("right")))
        // Two of one name and neither of the year: no telling which.
        hits(group("blue", "Nirvana", "1994-05-10"), group("green", "Nirvana", "2001-05-15"))
        AlbumDates.fill(listOf(album("which", "Nirvana", year = 2008)), 1) { null }
        assertNull(AlbumDates.dayOf(album("which", year = 2008)))
        assertFalse("and it is not asked about again tomorrow", AlbumDates.wants(album("which", year = 2008)))
    }

    @Test
    fun `without MusicBrainz the date tag serves, and a server with no such API costs nothing`() = runBlocking {
        AlbumDates.fill(listOf(album("tag")), 1) { NavidromeAlbum(it, date = "1991-09-24") }
        assertEquals(LocalDate.of(1991, 9, 24), AlbumDates.dayOf(album("tag")))
        AlbumDates.fill(listOf(album("plain")), 1) { throw NavidromeException(NavidromeException.Kind.NOT_AN_API, "no") }
        assertNull(AlbumDates.dayOf(album("plain")))
    }

    @Test
    fun `the booklet may be another edition's, and its links are safe ones`() = runBlocking {
        val archive = Booklets.archive
        Booklets.archive = server.url("/").toString().trimEnd('/')
        try {
            answers["release-group/rg"] = group("rg", "Nevermind", "1991-09-24")
            AlbumDates.fill(listOf(album()), 1) { NavidromeAlbum(it, mbzReleaseGroupId = "rg") }
            fun release(id: String, pictures: Int) = """{"id":"$id","cover-art-archive":{"count":$pictures}}"""
            answers["release"] = """{"releases":[${release("few", 2)},${release("many", 9)},${release("cover", 1)}]}"""
            fun image(n: String, type: String) = """{"types":["$type"],"image":"http://x/$n.jpg","thumbnails":{"1200":"http://x/$n-1200.jpg","small":"http://x/$n-250.jpg"}}"""
            answers["/release/many"] = """{"images":[${image("a", "Medium")},${image("b", "Booklet")},${image("c", "Front")},${image("d", "Matrix/Runout")}]}"""
            val pages = Booklets.inArchive(album())
            assertEquals(listOf("c", "b", "a").map { "https://x/$it-1200.jpg" }, pages.map { it.url })
            assertEquals("https://x/c-250.jpg", pages.first().thumbnailUrl)
        } finally {
            Booklets.archive = archive
        }
    }

    @Test
    fun `an album is told from the single named like it`() = runBlocking {
        fun hit(id: String, type: String, day: String) = group(id, "Nevermind", day).dropLast(1) + ",\"primary-type\":\"$type\"}"
        answers["release-group"] = "{\"release-groups\":[${hit("s", "Single", "1991-08-01")},${hit("a", "Album", "1991-09-24")}]}"
        AlbumDates.fill(listOf(album("long").copy(songCount = 12), album("tagged").copy(releaseTypes = listOf("single")), album("short").copy(songCount = 2)), 3) { null }
        assertEquals("a", AlbumDates.groupOf("long"))
        assertEquals("s", AlbumDates.groupOf("tagged"))
        assertNull("could be either", AlbumDates.groupOf("short"))
    }

    @Test
    fun `a busy answer puts the rest off without forgetting them`() = runBlocking {
        answers["release-group/one"] = group("one", "Nevermind", "1991-09-24")
        answers["release-group/two"] = "busy"
        val albums = listOf(album("one"), album("two"), album("three"))
        assertEquals(1, AlbumDates.fill(albums, 10) { NavidromeAlbum(it, mbzReleaseGroupId = it) })
        // Asked more than once while busy, and the third not at all.
        assertEquals(listOf("release-group/one", "release-group/two"), asked.distinct())
        assertTrue(asked.size > 2)
        assertTrue(AlbumDates.wants(album("two")) && AlbumDates.wants(album("three")))
    }
}
