package com.spacemusic.data.albums

import com.spacemusic.data.subsonic.SubsonicAlbum
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class AnniversariesTest {

    private fun day(text: String) = LocalDate.parse(text)

    private fun album(id: String, name: String = id, artist: String = "Someone", types: List<String>? = null) =
        SubsonicAlbum(id = id, name = name, artist = artist, releaseTypes = types)

    private fun on(
        day: String,
        dates: Map<SubsonicAlbum, String>,
        plays: Map<String, Long> = emptyMap(),
        starred: Set<String> = emptySet(),
    ) = Anniversaries.on(
        day(day), dates.keys.toList(),
        dayOf = { dates[it]?.let(LocalDate::parse) },
        plays = { plays[it.id] ?: 0L },
        starred = { it.id in starred },
    )

    @Test
    fun `an album turns a year older on its own day alone`() {
        assertEquals(35, Anniversaries.yearsOn(day("2026-09-24"), day("1991-09-24")))
        assertNull(Anniversaries.yearsOn(day("2026-09-25"), day("1991-09-24")))
        assertNull("the day it comes out is not an anniversary", Anniversaries.yearsOn(day("2026-09-24"), day("2026-09-24")))
        assertNull("nor is one still to come", Anniversaries.yearsOn(day("2026-09-24"), day("2027-09-24")))
    }

    @Test
    fun `an album out on the 29th of February has a day every year`() {
        assertEquals(1, Anniversaries.yearsOn(day("2025-02-28"), day("2024-02-29")))
        assertEquals(4, Anniversaries.yearsOn(day("2028-02-29"), day("2024-02-29")))
        assertNull(Anniversaries.yearsOn(day("2028-02-28"), day("2024-02-29")))
    }

    @Test
    fun `the album most played leads, and a favourite before it`() {
        val a = album("a"); val b = album("b"); val c = album("c")
        val dates = mapOf(a to "2013-05-01", b to "2014-05-01", c to "2012-05-01")
        assertEquals(listOf("b", "a", "c"), on("2026-05-01", dates, plays = mapOf("b" to 40, "a" to 3)).map { it.album.id })
        assertEquals("a", on("2026-05-01", dates, plays = mapOf("b" to 4, "a" to 3), starred = setOf("a")).first().album.id)
    }

    @Test
    fun `the editions of an album are one anniversary, and singles none`() {
        val plain = album("1", "Nevermind", "Nirvana")
        val deluxe = album("2", "Nevermind (30th Anniversary Super Deluxe)", "Nirvana")
        val single = album("3", "Come as You Are", "Nirvana", types = listOf("Single"))
        val turned = on("2026-09-24", mapOf(plain to "1991-09-24", deluxe to "1991-09-24", single to "1991-09-24"), plays = mapOf("2" to 9))
        assertEquals(listOf("2" to 35), turned.map { it.album.id to it.years })
    }

    @Test
    fun `an edition is known by the name without it, and another recording is not one`() {
        mapOf(
            "Nevermind (Deluxe Edition)" to "Nevermind",
            "Construção [Edição Especial de 50 Anos]" to "Construção",
            "OK Computer - Remastered 2017" to "OK Computer",
            "Abbey Road (2019 Mix) [Super Deluxe]" to "Abbey Road (2019 Mix)",
            "Ghost Stories (Live)" to "Ghost Stories (Live)",
            "1989 (Taylor's Version)" to "1989 (Taylor's Version)",
            "Discovery" to "Discovery",
            "(Deluxe)" to "(Deluxe)",
        ).forEach { (full, base) -> assertEquals(base, AlbumNames.base(full)) }
        assertEquals(AlbumNames.key(album("1", "Elis & Tom")), AlbumNames.key(album("2", "Elis and Tom (Remastered)")))
        assertNotEquals("names in another script still differ", AlbumNames.key(album("1", "無罪モラトリアム")), AlbumNames.key(album("2", "勝訴ストリップ")))
    }
}
