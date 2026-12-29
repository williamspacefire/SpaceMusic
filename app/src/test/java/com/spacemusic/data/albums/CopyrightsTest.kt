package com.spacemusic.data.albums

import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicDate
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

class CopyrightsTest {

    private lateinit var server: MockWebServer
    private val asked = CopyOnWriteArrayList<String>()
    /** By what the address has in it, the first that fits. */
    private val answers = LinkedHashMap<String, String>()
    private var shopIsShut = false
    private val shop = Copyrights.shop
    private val musicBrainz = MusicBrainz.base
    private val locale = Locale.getDefault()

    @Before
    fun start() {
        Locale.setDefault(Locale.US)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = java.net.URLDecoder.decode(request.path!!, "UTF-8")
                asked += path
                if (shopIsShut && "/ws/2/" !in path) return MockResponse().setResponseCode(403)
                return MockResponse().setBody(answers.entries.firstOrNull { it.key in path }?.value ?: "{}")
            }
        }
        server.start()
        server.url("/").toString().trimEnd('/').let { Copyrights.shop = it; MusicBrainz.base = it }
    }

    @After
    fun stop() {
        Locale.setDefault(locale)
        Copyrights.shop = shop
        MusicBrainz.base = musicBrainz
        server.shutdown()
    }

    private fun album(name: String = "Nevermind", year: Int? = 1991, artist: String = "Nirvana") =
        SubsonicAlbum(id = "al", name = name, artist = artist, year = year)

    private fun offer(name: String, line: String?, artist: String = "Nirvana") =
        """{"collectionName":"$name","artistName":"$artist"${line?.let { ""","copyright":"$it"""" }.orEmpty()}}"""

    private fun results(vararg offers: String) = """{"results":[${offers.joinToString(",")}]}"""

    private fun find(album: SubsonicAlbum = album(), group: String? = null) = runBlocking { Copyrights.find(album) { group } }

    @Test
    fun `the shop's line for the album is the one`() {
        answers["entity=album"] = results(
            offer("Nevermind", "℗ 2017 Somebody", artist = "Dennis Lloyd"),
            offer("Bleach", "℗ 1989 Sub Pop"),
            offer("Nevermind", null),
            offer("Nevermind (Remastered)", "℗ 1991 Geffen"),
        )
        assertEquals(Copyrights.Found(listOf("℗ 1991 Geffen")), find())
        assertEquals(1, asked.size)
    }

    @Test
    fun `an album the search misses is on the artist's own list`() {
        answers["entity=musicArtist"] = results("""{"artistName":"Nirvana UK","artistId":1}""", """{"artistName":"NIRVANA","artistId":2}""")
        answers["lookup?id=2"] = results("""{"artistName":"Nirvana"}""", offer("Nevermind (30th Anniversary)", "℗ 2021 UMG"), offer("Nevermind", "℗ 2011 Geffen"))
        assertEquals("no line is of its year, and this one is the nearest", listOf("℗ 2011 Geffen"), find().lines)
        assertTrue(asked.none { "lookup?id=1" in it })
    }

    @Test
    fun `an edition has its own line`() {
        answers["entity=album"] = results(offer("Nevermind", "℗ 1991 Geffen"), offer("Nevermind (30th Anniversary)", "℗ 2021 UMG"))
        assertEquals(listOf("℗ 2021 UMG"), find(album("Nevermind (30th Anniversary)", 2021)).lines)
        assertEquals(listOf("℗ 2021 UMG"), find(album("Nevermind", 1991).copy(year = null, releaseDate = SubsonicDate(2021))).lines)
        assertEquals(listOf("℗ 1991 Geffen"), find(album("Nevermind", null)).lines)
    }

    @Test
    fun `a name in other letters is looked for where they are read`() {
        answers["country=jp"] = results(offer("First Love", "℗ 1999 EMI", artist = "宇多田ヒカル"))
        assertEquals(listOf("℗ 1999 EMI"), find(album("First Love", 1999, "宇多田ヒカル")).lines)
        assertEquals(1, asked.size)
    }

    private fun edition(id: String, date: String, label: String, vararg owners: Pair<String, String>) =
        """{"id":"$id","date":"$date","label-info":[{"label":{"name":"$label"}}],"relations":[${
            owners.joinToString(",") { (type, name) -> """{"type":"$type","begin":"1991","label":{"name":"$name"}}""" }
        }]}"""

    @Test
    fun `then the sleeves people copied, and at least the label`() {
        answers["release-group=rg"] = """{"releases":[${
            listOf(
                edition("late", "2011-01-01", "Late Records", "copyright" to "Late"),
                edition("first", "1991-09-24", "DGC", "copyright" to "Words", "phonographic copyright" to "Geffen", "phonographic copyright" to "MCA"),
            ).joinToString(",")
        }]}"""
        assertEquals(listOf("℗ 1991 Geffen / MCA"), find(group = "rg").lines)
        assertEquals("this very edition's before the nearest", listOf("© 1991 Late"), find(album().copy(musicBrainzId = "late"), "rg").lines)
        answers["release-group=rg"] = """{"releases":[${edition("a", "1991", "[no label]")},${edition("b", "1995", "DGC")}]}"""
        assertEquals(Copyrights.Found(labels = listOf("DGC")), find(group = "rg"))
        assertEquals(Copyrights.Found(), find())
    }

    @Test
    fun `a shop that could not be asked is asked again another day`() {
        shopIsShut = true
        answers["release-group=rg"] = """{"releases":[${edition("b", "1991", "DGC")}]}"""
        assertThrows(IOException::class.java) { find(group = "rg") }
        answers["release-group=rg"] = """{"releases":[${edition("b", "1991", "DGC", "phonographic copyright" to "Geffen")}]}"""
        assertEquals("but an answer is an answer", listOf("℗ 1991 Geffen"), find(group = "rg").lines)
    }
}
