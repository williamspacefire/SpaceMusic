package com.spacemusic.data.albums

import com.spacemusic.data.settings.SyncPeriodicity
import com.spacemusic.data.subsonic.SubsonicAlbum
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryWatchTest {

    private fun album(id: String, name: String = "Album $id", created: String = "2026-01-01") =
        SubsonicAlbum(id = id, name = name, artist = "Someone", created = created)

    private val had = (1..20).map { album("old$it") }
    private val known = LibraryWatch.seen(LibraryWatch.Known(), "home", had)

    private fun fresh(rows: List<SubsonicAlbum>, known: LibraryWatch.Known = this.known, server: String = "home") =
        LibraryWatch.fresh(known, server, rows).map { it.id }

    @Test
    fun `what the library already had is no news, and neither is another server's`() {
        assertTrue(fresh(had, LibraryWatch.Known()).isEmpty())
        assertTrue(fresh(had).isEmpty())
        assertTrue(fresh(listOf(album("new")), server = "away").isEmpty())
    }

    @Test
    fun `an album that arrived is announced once, the latest first`() {
        val rows = listOf(album("a", created = "2026-12-01"), album("b", created = "2026-12-03")) + had
        assertEquals(listOf("b", "a"), fresh(rows))
        assertTrue(fresh(rows, LibraryWatch.seen(known, "home", rows)).isEmpty())
    }

    @Test
    fun `an album gone for a while is not new when it is back`() {
        val without = LibraryWatch.seen(known, "home", had.drop(5))
        assertTrue(fresh(had, without).isEmpty())
    }

    @Test
    fun `a server that numbered its albums anew has nothing new but what is`() {
        val renumbered = had.map { it.copy(id = "re-${it.id}") }
        assertEquals(listOf("new"), fresh(renumbered + album("new")))
        // One of them alone is another copy that came in, and worth a word.
        assertEquals(listOf("re-old1"), fresh(listOf(renumbered.first())))
    }

    @Test
    fun `another server starts over, and keeps the anniversary announced`() {
        val away = LibraryWatch.seen(known.copy(anniversariesOn = 7), "away", listOf(album("x")))
        assertEquals(setOf("x"), away.ids)
        assertEquals(7L, away.anniversariesOn)
    }

    @Test
    fun `it looks as often as the most impatient of the settings asks`() {
        assertEquals(1L, LibraryWatch.hours(SyncPeriodicity.DAILY, newAlbums = true, anniversaries = true, library = true))
        assertEquals(3L, LibraryWatch.hours(SyncPeriodicity.WEEKLY, newAlbums = false, anniversaries = true, library = true))
        assertEquals(24L, LibraryWatch.hours(SyncPeriodicity.DAILY, newAlbums = false, anniversaries = false, library = true))
        assertNull(LibraryWatch.hours(SyncPeriodicity.OFF, newAlbums = false, anniversaries = false, library = true))
        assertNull(LibraryWatch.hours(SyncPeriodicity.HOURLY, newAlbums = true, anniversaries = true, library = false))
    }
}
