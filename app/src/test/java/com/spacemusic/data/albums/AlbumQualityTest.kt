package com.spacemusic.data.albums

import com.spacemusic.data.model.AlbumQuality
import com.spacemusic.data.model.AlbumQuality.Tier
import com.spacemusic.data.remote.Mp4Audio
import com.spacemusic.data.subsonic.SubsonicSong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlbumQualityTest {

    private var made = 0

    private fun song(suffix: String?, bits: Int? = null, hz: Int? = null, kbps: Int? = null, seconds: Int = 200) =
        SubsonicSong(id = "s${made++}", suffix = suffix, bitDepth = bits, samplingRate = hz, bitRate = kbps, duration = seconds, size = 7L)

    private fun of(vararg songs: SubsonicSong) = AlbumQualityReader.of(songs.toList()).singleOrNull()

    /** [songs] with what each one's header says. */
    private fun read(vararg songs: Pair<SubsonicSong, Mp4Audio>) =
        AlbumQualityReader.of(songs.map { it.first }, songs.associate { (song, header) -> song.id to header.copy(size = 7L) })

    @Test
    fun `a CD, a 24-bit and a 32-bit album each get their name`() {
        assertEquals(AlbumQuality(Tier.LOSSLESS, listOf("FLAC"), listOf(16), 900..900, listOf(44_100)), of(song("flac", 16, 44_100, 900)))
        assertEquals(AlbumQuality(Tier.HI_RES, listOf("FLAC"), listOf(24), 2800..2800, listOf(96_000)), of(song("FLAC", 24, 96_000, 2800)))
        assertEquals(AlbumQuality(Tier.HI_RES, listOf("WAV"), listOf(32), 3072..3072, listOf(48_000)), of(song("wav", 32, 48_000, 3072)))
        assertEquals("the rate alone is enough, as in the player", Tier.HI_RES, of(song("flac", 16, 96_000))?.tier)
        assertEquals(Tier.HI_RES, of(song("dsf", 1, 2_822_400, 5645))?.tier)
    }

    @Test
    fun `one track at CD quality and the album is not all hi-res`() {
        assertEquals(
            AlbumQuality(Tier.LOSSLESS, listOf("FLAC"), listOf(16, 24), 1500..1500, listOf(44_100, 96_000)),
            of(song("flac", 24, 96_000, 2000), song("flac", 16, 44_100, 1000)),
        )
    }

    @Test
    fun `the bitrate is the album's average, by the length of its tracks`() {
        assertEquals(950..950, of(song("flac", 16, 44_100, 1000, seconds = 270), song("flac", 16, 44_100, 500, seconds = 30))?.kbps)
        assertEquals("lengths not told", 750..750, of(song("flac", kbps = 1000, seconds = 0), song("flac", kbps = 500, seconds = 0))?.kbps)
        assertNull(of(song("flac", 16, 44_100))?.kbps)
    }

    @Test
    fun `a lossy album is told by its format, and claims no depth`() {
        assertEquals(AlbumQuality(Tier.LOSSY, listOf("MP3"), emptyList(), 320..320), of(song("mp3", 16, 44_100, 320)))
        assertEquals(
            AlbumQuality(Tier.MIXED, listOf("FLAC", "MP3"), emptyList(), 320..1000),
            of(song("flac", 16, 44_100, 1000), song("mp3", null, 44_100, 320)),
        )
    }

    @Test
    fun `an m4a not read yet is one codec or the other by what only one can be`() {
        assertEquals(AlbumQuality(Tier.LOSSY, listOf("AAC"), emptyList(), 256..256), of(song("m4a", 16, 44_100, 256)))
        assertEquals(AlbumQuality(Tier.LOSSLESS, listOf("ALAC"), listOf(16), 880..880, listOf(44_100)), of(song("m4a", 16, 44_100, 880)))
        assertEquals(Tier.HI_RES, of(song("m4a", 24, 48_000))?.tier)
    }

    @Test
    fun `what could be Dolby is called nothing until it is read`() {
        val track = song("m4a", 16, 48_000, 768)
        assertTrue(AlbumQualityReader.of(listOf(track)).isEmpty())
        assertTrue(AlbumQualityReader.of(listOf(song("m4a"))).isEmpty())
        assertEquals(listOf(AlbumQuality(Tier.DOLBY_ATMOS, listOf("EAC3-JOC"), kbps = 768..768)), read(track to Mp4Audio("eac3-joc", 768)))
        assertEquals(listOf(AlbumQuality(Tier.LOSSLESS, listOf("ALAC"), listOf(16), 768..768, listOf(48_000))), read(track to Mp4Audio("alac", 1536, 16)))
        assertEquals("read, and nothing known", listOf(AlbumQuality(Tier.LOSSY, listOf("M4A"), kbps = 768..768)), read(track to Mp4Audio("")))
    }

    @Test
    fun `the header fills in what the server has not`() {
        assertEquals(listOf(AlbumQuality(Tier.DOLBY_ATMOS, listOf("EAC3-JOC"), kbps = 768..768)), read(song("m4a") to Mp4Audio("eac3-joc", 768)))
        assertEquals(listOf(AlbumQuality(Tier.HI_RES, listOf("ALAC"), listOf(24), 1600..1600, listOf(48_000))), read(song("m4a", hz = 48_000) to Mp4Audio("alac", 1600, 24)))
        assertEquals(listOf(AlbumQuality(Tier.DOLBY_AUDIO, listOf("EAC3"), kbps = 448..448)), read(song("m4a") to Mp4Audio("eac3", 448)))
    }

    @Test
    fun `an album in both has a line for each`() {
        val flac = song("flac", 24, 96_000, 2800)
        assertEquals(
            listOf(
                AlbumQuality(Tier.DOLBY_ATMOS, listOf("EAC3-JOC"), kbps = 768..768, tracks = 2),
                AlbumQuality(Tier.HI_RES, listOf("FLAC"), listOf(24), 2800..2800, listOf(96_000)),
            ),
            read(song("m4a") to Mp4Audio("eac3-joc", 768), flac to Mp4Audio(""), song("m4a") to Mp4Audio("eac3-joc", 768)),
        )
    }

    @Test
    fun `a file put in another's place is read again`() {
        val track = song("m4a", 16, 48_000)
        val files = mapOf(track.id to Mp4Audio("eac3-joc", 768, size = 7L))
        assertFalse(AlbumQualityReader.isUnread(track, files))
        assertTrue(AlbumQualityReader.isUnread(track.copy(size = 8L), files))
        assertTrue(AlbumQualityReader.isUnread(track, emptyMap()))
        assertFalse(AlbumQualityReader.isUnread(song("flac"), emptyMap()))
    }

    @Test
    fun `nothing told is nothing shown`() {
        assertNull(of())
        assertNull(of(song(null, kbps = 900), song("", 24)))
    }
}
