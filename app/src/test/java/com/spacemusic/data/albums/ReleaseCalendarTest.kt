package com.spacemusic.data.albums

import com.spacemusic.data.albums.ReleaseCalendar.Kind
import com.spacemusic.data.albums.ReleaseCalendar.Release
import com.spacemusic.data.albums.ReleaseCalendar.Status
import com.spacemusic.data.albums.ReleaseCalendar.releasesOf
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicSong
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
import java.time.YearMonth
import java.util.concurrent.CopyOnWriteArrayList

class ReleaseCalendarTest {

    @get:Rule val temporary = TemporaryFolder()

    private val server = MockWebServer()
    private val asked = CopyOnWriteArrayList<String>()
    private val elsewhere = MusicBrainz.base
    private var releases = ""
    private var naming = ""
    private var down = false
    private var downAfter = Int.MAX_VALUE
    private val march = YearMonth.of(2090, 3)

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val query = request.requestUrl!!.queryParameter("query")!!
                asked += query
                if (down || asked.size > downAfter) return MockResponse().setResponseCode(500)
                return MockResponse().setBody("""{"release-groups":[${if ("firstreleasedate" in query) releases else naming}]}""")
            }
        }
        server.start()
        MusicBrainz.base = server.url("/").toString().trimEnd('/')
        runBlocking { ReleaseCalendar.open(File(temporary.root, "calendar.json")) }
    }

    @After
    fun stop() {
        MusicBrainz.base = elsewhere
        server.shutdown()
    }

    private fun hit(id: String, title: String, date: String, artist: String = "Ado", artistId: String = "ado-jp", type: String = "Album", also: String = "") =
        """{"id":"$id","title":"$title","first-release-date":"$date","primary-type":"$type","secondary-types":[$also],
            "artist-credit":[{"name":"$artist","artist":{"id":"$artistId","name":"$artist"}}]}"""

    private fun album(id: String, name: String, artist: String = "Ado", artistId: String = "a1", songs: Int = 10) =
        SubsonicAlbum(id = id, name = name, artist = artist, artistId = artistId, songCount = songs)

    private val artists = ReleaseCalendar.followed(listOf(album("al1", "Kyogen"), album("al2", "Zanmu (Deluxe Edition)")))

    @Test
    fun `the library's artists are followed, and samplers are nobody's`() {
        val followed = ReleaseCalendar.followed(
            listOf(album("1", "Kyogen"), album("2", "Hits", "Various Artists", "va"), album("3", "X", "Nobody", "")),
        )
        assertEquals(listOf("Ado"), followed.map { it.name })
        assertEquals(listOf("Kyogen", "Zanmu"), artists.single().titles)
    }

    @Test
    fun `of two artists of one name the library's is the one shown`() = runBlocking {
        releases = listOf(
            hit("new", "Third", "2090-03-05"),
            hit("other", "Not Hers", "2090-03-06", artistId = "ado-tr"),
            hit("month", "Fourth", "2090-03"),
            hit("year", "Fifth", "2090"),
            hit("april", "Live", "2090-04-01", also = "\"Live\""),
        ).joinToString(",")
        naming = hit("k", "Kyogen", "2022-01-26") + "," + hit("z", "Unrelated", "2022", artistId = "ado-tr")
        ReleaseCalendar.refresh(march, artists)

        val shown = ReleaseCalendar.kept.value.releasesOf(march)
        assertEquals(listOf("month", "new"), shown.map { it.id })
        assertEquals(listOf("a1"), shown.last().artistIds)
        assertNull(shown.first().day)
        assertEquals(Kind.OTHER, ReleaseCalendar.kept.value.releasesOf(march.plusMonths(1)).single().kind)
        assertTrue("[2090-01-01 TO 2090-06-30]" in asked.first())

        // Kept for the day, and the artist is known from here on.
        ReleaseCalendar.refresh(march, artists)
        assertEquals(2, asked.size)
        ReleaseCalendar.refresh(march, artists, force = true)
        assertEquals(3, asked.size)
    }

    @Test
    fun `namesakes nobody can tell apart are left out, a lone one is not`() = runBlocking {
        releases = hit("one", "A", "2090-03-05") + "," + hit("two", "B", "2090-03-06", artistId = "ado-tr")
        ReleaseCalendar.refresh(march, artists)
        assertTrue(ReleaseCalendar.kept.value.releasesOf(march).isEmpty())
        releases = hit("one", "A", "2090-03-05")
        ReleaseCalendar.refresh(march, artists, force = true)
        assertEquals("one", ReleaseCalendar.kept.value.releasesOf(march).single().id)
    }

    @Test
    fun `what was found stays when it cannot be asked for again, and is read back`() = runBlocking {
        releases = hit("new", "Third", "2090-03-05")
        ReleaseCalendar.refresh(march, artists)
        down = true
        ReleaseCalendar.refresh(march, artists, force = true)
        assertEquals(ReleaseCalendar.State.Failed, ReleaseCalendar.state.value)
        val file = File(temporary.root, "calendar.json")
        ReleaseCalendar.open(File(temporary.root, "none.json"))
        assertTrue(ReleaseCalendar.kept.value.halves.isEmpty())
        ReleaseCalendar.open(file)
        assertEquals("Third", ReleaseCalendar.kept.value.releasesOf(march).single().title)
        assertFalse(ReleaseCalendar.isDue(march, artists))
        assertTrue(ReleaseCalendar.isDue(march, artists + ReleaseCalendar.Followed("b", "Other", listOf("X"))))
        assertTrue(ReleaseCalendar.isDue(march.plusMonths(4), artists))
    }

    @Test
    fun `a look cut short goes on from where it stopped`() = runBlocking {
        val many = ReleaseCalendar.followed((1..50).map { album("al$it", "Album $it", "Artist $it", "a$it") })
        releases = hit("new", "Third", "2090-03-05", "Artist 1", "one")
        downAfter = 1
        ReleaseCalendar.refresh(march, many)
        assertEquals(ReleaseCalendar.State.Failed, ReleaseCalendar.state.value)
        downAfter = Int.MAX_VALUE
        asked.clear()
        ReleaseCalendar.refresh(march, many)
        assertEquals("the second group alone", 1, asked.count { "firstreleasedate" in it })
        assertEquals("new", ReleaseCalendar.kept.value.releasesOf(march).single().id)
    }

    private fun release(title: String, kind: Kind, date: String = "2026-12-23") = Release("r", title, "Ado", listOf("a1"), date, kind)

    @Test
    fun `an album is had in any edition, and a single on the album it is on`() {
        val shelf = ReleaseCalendar.Shelf(
            listOf(album("al1", "Kyogen (Deluxe Edition)"), album("s1", "Usseewa", songs = 1), album("x", "Kyogen", "Else", "a2")),
            listOf(SubsonicSong(id = "1", title = "Odo", artistId = "a1", albumId = "al1"), SubsonicSong(id = "2", title = "Show", artistId = "a2", albumId = "x")),
        )
        assertEquals("al1", shelf.albumOf(release("KYOGEN", Kind.ALBUM)))
        assertEquals("al1", shelf.albumOf(release("Odo (feat. Someone)", Kind.SINGLE)))
        assertEquals("s1", shelf.albumOf(release("Usseewa", Kind.SINGLE)))
        assertNull("the single is not the album", shelf.albumOf(release("Usseewa", Kind.ALBUM)))
        assertNull("another artist's song", shelf.albumOf(release("Show", Kind.SINGLE)))
    }

    @Test
    fun `had, missing or still to come`() {
        val today = LocalDate.of(2026, 12, 29)
        fun status(date: String, had: Boolean = false) = ReleaseCalendar.statusOf(release("T", Kind.ALBUM, date), had, today)
        assertEquals(Status.MISSING, status("2026-12-29"))
        assertEquals(Status.UPCOMING, status("2026-12-30"))
        assertEquals(Status.MISSING, status("2026-12"))
        assertEquals(Status.UPCOMING, status("2027-01"))
        assertEquals(Status.IN_LIBRARY, status("2027-01-04", had = true))
    }
}
