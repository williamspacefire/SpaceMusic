package com.spacemusic.data.albums

import com.spacemusic.data.model.ReleaseDay
import com.spacemusic.data.navidrome.NavidromeSongTags
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicAlbumCredits
import com.spacemusic.data.subsonic.SubsonicDate
import com.spacemusic.data.subsonic.SubsonicDisc
import com.spacemusic.data.subsonic.SubsonicLabel
import com.spacemusic.data.subsonic.SubsonicSong
import com.spacemusic.data.subsonic.SubsonicSongs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlbumPageTest {

    private fun album(id: String, name: String, year: Int? = null, songs: Int = 12, artist: String = "ar", types: List<String>? = null) =
        SubsonicAlbum(id = id, name = name, artist = "Someone", artistId = artist, year = year, songCount = songs, releaseTypes = types)

    private fun song(id: String, disc: Int?) = SubsonicSong(id = id, title = id, discNumber = disc)

    @Test
    fun `an album on two discs says which tracks are on each`() {
        val row = album("al", "Mellon Collie").copy(discTitles = listOf(SubsonicDisc(1, "Dawn to Dusk"), SubsonicDisc(2, "")))
        val discs = AlbumFactsReader.facts(row, listOf(song("a", 1), song("b", 2), song("c", 2)), "home").discs
        assertEquals(listOf(1 to "Dawn to Dusk", 2 to null), discs.map { it.number to it.title })
        assertEquals(listOf(SubsonicSongs.packedId("home", "b"), SubsonicSongs.packedId("home", "c")), discs[1].videoIds)
        assertTrue(AlbumFactsReader.facts(row, listOf(song("a", 1), song("b", null)), "home").discs.isEmpty())
    }

    @Test
    fun `the date is told as far as it is known, and an edition's when it is another`() {
        val reissue = album("al", "Nevermind", 1991).copy(
            originalReleaseDate = SubsonicDate(1991, 9, 24), releaseDate = SubsonicDate(2011, 9, 27),
            version = "Deluxe", recordLabels = listOf(SubsonicLabel("DGC"), SubsonicLabel("DGC"), SubsonicLabel("")),
        )
        val facts = AlbumFactsReader.facts(reissue, emptyList(), "home")
        assertEquals(ReleaseDay(1991, 9, 24), facts.released)
        assertEquals(ReleaseDay(2011, 9, 27), facts.editionReleased)
        assertEquals(listOf("DGC"), facts.labels)
        val month = AlbumFactsReader.facts(album("x1", "X", 1984).copy(originalReleaseDate = SubsonicDate(1984, 5)), emptyList(), "home")
        assertEquals(ReleaseDay(1984, 5), month.released)
        assertNull(month.editionReleased)
        assertEquals(ReleaseDay(1984), AlbumFactsReader.facts(album("x2", "X", 1984), emptyList(), "home").released)
        assertNull(AlbumFactsReader.facts(album("x3", "X"), emptyList(), "home").released)
    }

    @Test
    fun `the artist's albums stand in order, one of each, the open edition for its own`() {
        val open = album("3b", "Third (Deluxe Edition)", 2008)
        val library = listOf(
            album("3", "Third", 2008), open, album("1", "First", 1994), album("2", "Second", 1997),
            album("s", "A Single", 1995, songs = 2), album("e", "An EP", 1996, types = listOf("EP")),
            album("o", "Another's", 1995, artist = "else"),
        )
        assertEquals(listOf("1", "2", "3b"), AlbumFactsReader.discographyOf(open, library).map { it.id })
        assertEquals(listOf("3"), AlbumFactsReader.editionsOf(open, library).map { it.id })
        assertTrue("one album is no timeline", AlbumFactsReader.discographyOf(open, listOf(open)).isEmpty())
    }

    private fun by(role: String, name: String, detail: String? = null) =
        SubsonicAlbumCredits.Contributor(role, detail, SubsonicAlbumCredits.Artist("id-$name", name))

    @Test
    fun `the names of each track become the record's credits`() {
        val credits = AlbumNotebook.creditsOf(
            SubsonicAlbumCredits(
                SubsonicAlbumCredits.Album(
                    listOf(
                        SubsonicAlbumCredits.Song("1", listOf(by("composer", "Kurt"), by("producer", "Butch"), by("performer", "Dave", "Drums"))),
                        SubsonicAlbumCredits.Song("2", listOf(by("composer", "Kurt"), by("composer", "Krist"), by("performer", "Dave", "Vocals"), by("albumartist", "Nirvana"))),
                        SubsonicAlbumCredits.Song("3", listOf(by("composer", "Kurt"), by("composer", ""))),
                        SubsonicAlbumCredits.Song("4"),
                    ),
                ),
            ),
        )
        val sheet = CreditSheet.of(credits)
        assertEquals(listOf("performer", "composer", "producer"), sheet.map { it.role })
        assertEquals(listOf("drums", "vocals"), sheet[0].names.single().details)
        assertEquals(listOf("Kurt", "Krist"), sheet[1].names.map { it.name })
        val numbers = mapOf("1" to 1, "2" to 2, "3" to 3, "4" to 4)
        assertEquals("1–3", CreditSheet.tracks(sheet[1].names[0], numbers))
        assertEquals("2", CreditSheet.tracks(sheet[1].names[1], numbers))
        assertNull("on every track, nothing needs saying", CreditSheet.tracks(sheet[1].names[0], numbers - "4"))
    }

    @Test
    fun `the notes are read without their markup`() {
        assertEquals(
            "Nevermind is the second album.\n\nIt \"broke\" & sold.",
            AlbumStories.plain("Nevermind is the <b>second</b> album.<br/>\n It &quot;broke&quot; &amp; sold. <a href=\"https://www.last.fm/music/x\">Read more on Last.fm</a>."),
        )
        assertEquals("", AlbumStories.plain("<a href=\"https://www.last.fm/music/x\">Read more on Last.fm</a>"))
    }

    private fun tagged(vararg copyrights: String?) =
        copyrights.map { NavidromeSongTags(tags = if (it == null) null else mapOf("copyright" to listOf(it), "mood" to listOf("Calm"))) }

    @Test
    fun `the copyright is told once, with its sign`() {
        assertEquals(listOf("℗ 2018 Columbia"), Copyrights.of(tagged("℗ 2018 Columbia", null, "℗ 2018 Columbia")))
        assertEquals(listOf("© 2018 Columbia"), Copyrights.of(tagged("2018  Columbia ")))
        assertEquals(listOf("℗ 2018 Sony © 2018 Columbia"), Copyrights.of(tagged("(P) 2018 Sony (c) 2018 Columbia")))
        assertEquals(listOf("Copyright 2018 Columbia"), Copyrights.of(tagged("Copyright 2018 Columbia")))
        assertEquals(emptyList<String>(), Copyrights.of(tagged(null, " ")))
        assertEquals("the commonest of a collection's, and not all of them", listOf("© b", "© a", "© c"), Copyrights.of(tagged("a", "b", "b", "c", "d")))
    }

    @Test
    fun `a label the copyright names is not told again`() {
        assertEquals(listOf("Epic"), Copyrights.unnamed(listOf("Columbia", "Epic"), listOf("℗ 2018 COLUMBIA Records")))
        assertEquals(listOf("Columbia"), Copyrights.unnamed(listOf("Columbia"), emptyList()))
    }
}
