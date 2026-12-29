package com.spacemusic.data.albums

import com.spacemusic.data.albums.LibraryHealth.Issue
import com.spacemusic.data.model.AlbumQuality.Tier
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicSong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryHealthTest {

    private fun song(
        id: String, title: String = "Song $id", track: Int? = 1, genre: String? = "Rock", year: Int? = 1991, artist: String = "Nirvana",
        suffix: String = "flac", bits: Int? = 16, hz: Int = 44_100, kbps: Int? = 900, seconds: Int = 200, disc: Int? = 1,
    ) = SubsonicSong(
        id = id, title = title, track = track, genre = genre, year = year, artist = artist, artistId = artist, album = "Nevermind", suffix = suffix,
        bitDepth = bits, samplingRate = hz, bitRate = kbps, duration = seconds, discNumber = disc, size = 10,
    )

    private fun album(id: String, name: String = "Nevermind") = SubsonicAlbum(id = id, name = name, artist = "Nirvana", artistId = "n")

    private fun report(vararg shelves: Pair<SubsonicAlbum, List<SubsonicSong>>) =
        LibraryHealth.of(shelves.map { it.first }) { id -> shelves.first { it.first.id == id }.second }

    @Test
    fun `a library in order has nothing to mend`() {
        val report = report(album("a") to listOf(song("1", track = 1), song("2", track = 2)))
        assertTrue(report.findings.isEmpty())
        assertEquals(0, report.badlyTagged)
        assertEquals(listOf(2, 1, 1), listOf(report.songs, report.albums, report.artists))
        assertEquals(400L to 20L, report.seconds to report.bytes)
    }

    @Test
    fun `empty tags are found, and a song with two of them is one song`() {
        val report = report(
            album("a") to listOf(song("1", track = 1, genre = " ", year = 0), song("2", track = 2, genre = null)),
            album("b", "Bleach") to listOf(song("3", track = null), song("4", track = 1, artist = "[Unknown Artist]")),
        )
        assertEquals(2, report.count(Issue.NO_GENRE))
        assertTrue(report.findings.getValue(Issue.NO_GENRE).single().whole)
        assertEquals(1, report.count(Issue.NO_YEAR))
        assertFalse(report.findings.getValue(Issue.NO_YEAR).single().whole)
        assertEquals(1, report.count(Issue.NO_TRACK))
        assertEquals(1, report.count(Issue.NO_ARTIST))
        assertEquals(4, report.badlyTagged)
    }

    @Test
    fun `a file's name is told from a title with a number in it`() {
        fun isFile(title: String) = LibraryHealth.has(song("1", title), Issue.FILE_NAME)
        listOf("01 - Breed", "03. Come as You Are", "05_Lithium", "polly.mp3", "").forEach { assertTrue(it, isFile(it)) }
        listOf("99 Problems", "7 Years", "1979", "22", "4:44", "1-800-273-8255", "3.14", "50 Ways to Say Goodbye", "No. 1").forEach { assertFalse(it, isFile(it)) }
    }

    @Test
    fun `numbers skipped are songs not there, disc by disc`() {
        fun gaps(vararg numbers: Pair<Int, Int?>) = LibraryHealth.gaps(numbers.map { (disc, track) -> song("$disc-$track", track = track, disc = disc) })
        assertEquals("", gaps(1 to 1, 1 to 2, 1 to 3))
        assertEquals("2, 4–6", gaps(1 to 1, 1 to 3, 1 to 7))
        assertEquals("2: 1", gaps(1 to 1, 2 to 2))
        assertEquals("", gaps(1 to null, 1 to 1))
        assertEquals("a year in the wrong tag is no number", "", gaps(1 to 1, 1 to 1991))
    }

    @Test
    fun `the same recording twice is found, a best-of or a live take is not`() {
        val report = report(
            album("a") to listOf(song("1", "Breed", 1), song("2", "Lithium", 2)),
            album("b", "Nevermind (Deluxe Edition)") to listOf(song("3", "Breed", 1, seconds = 201), song("4", "Lithium", 2, seconds = 320)),
            album("c", "Best Of") to listOf(song("5", "Breed", 1)),
        )
        assertEquals(setOf("1", "3"), report.findings.getValue(Issue.REPEATED).flatMap { it.songs }.map { it.id }.toSet())
    }

    @Test
    fun `each song is counted under its quality`() {
        val report = report(
            album("a") to listOf(
                song("1", track = 1), song("2", track = 2, bits = 24), song("3", track = 3, suffix = "mp3", bits = null, kbps = 128),
                song("4", track = 4, suffix = "mp3", bits = null, kbps = 320), song("5", track = 5, suffix = "m4a", hz = 48_000, bits = 16, kbps = 256),
            ),
        )
        assertEquals(listOf(Tier.HI_RES to 1, Tier.LOSSLESS to 1, Tier.LOSSY to 2, null to 1), report.quality)
        assertEquals(listOf("3"), report.findings.getValue(Issue.LOW_BITRATE).single().songs.map { it.id })
    }
}
