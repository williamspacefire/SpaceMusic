package com.spacemusic.data.subsonic

import com.spacemusic.data.subsonic.SubsonicRecents.Note
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecentsTest {

    @get:Rule val temporary = TemporaryFolder()

    private fun merged(
        notes: List<Note>,
        server: List<Note>,
        passed: Map<String, Long> = emptyMap(),
        limit: Int = 10,
    ) = SubsonicRecents.merged(notes, server.asSequence(), passed, limit)

    @Test
    fun `plays of other apps stand among this one's by when they happened`() {
        assertEquals(
            listOf("elsewhere", "here", "both", "older"),
            merged(
                notes = listOf(Note("here", 90_000), Note("both", 10_000)),
                server = listOf(Note("elsewhere", 100_000), Note("both", 50_000), Note("older", 20_000)),
            ),
        )
    }

    @Test
    fun `other apps' plays show however full this one's list is`() {
        val notes = (1..40).map { Note("n$it", 50_000L - it) }
        assertEquals("elsewhere", merged(notes, listOf(Note("elsewhere", 60_000)), limit = 12).first())
    }

    @Test
    fun `notes from before they were dated follow the dated plays in their own order`() {
        assertEquals(
            listOf("server", "a", "b"),
            merged(listOf(Note("a"), Note("b")), listOf(Note("server", 5_000))),
        )
    }

    @Test
    fun `a withdrawn play stays out until played again`() {
        val passed = mapOf("withdrawn" to 100_000L)
        assertEquals(emptyList<String>(), merged(emptyList(), listOf(Note("withdrawn", 100_500)), passed))
        assertEquals(listOf("withdrawn"), merged(emptyList(), listOf(Note("withdrawn", 200_000)), passed))
    }

    @Test
    fun `the server's plays survive a relaunch and say when their order moved`() {
        val folder = temporary.newFolder()
        ServerPlays.open(folder)
        fun play(id: String, at: Long, count: Long = 1) = ServerPlays.Play(id, count, at)
        assertTrue(ServerPlays.store("home", listOf(play("a", 10), play("b", 20))))
        assertFalse(ServerPlays.store("home", listOf(play("b", 20))))
        assertTrue(ServerPlays.store("home", listOf(play("a", 30, count = 7))))

        ServerPlays.open(folder)
        assertEquals(listOf("a", "b"), ServerPlays.latest("home").map { it.id })
        assertEquals(emptyList<String>(), ServerPlays.latest("another").map { it.id })
        assertEquals(7L, ServerPlays.countOf(SubsonicSong(id = "a", playCount = 3)))
        assertEquals(9L, ServerPlays.countOf(SubsonicSong(id = "a", playCount = 9)))
        ServerPlays.open(temporary.newFolder())
    }

    @Test
    fun `dates are read in the server's own offset too`() {
        assertEquals(1_766_434_800_000L, ServerPlays.millisOf("2025-12-22T20:20:00Z"))
        assertEquals(1_766_434_800_000L, ServerPlays.millisOf("2025-12-22T17:20:00.000-03:00"))
        assertEquals(null, ServerPlays.millisOf(""))
    }

    @Test
    fun `top songs run on past YouTube's into the most played`() {
        ServerPlays.open(temporary.newFolder())
        fun song(id: String, title: String, plays: Long) = SubsonicSong(id = id, title = title, playCount = plays)
        val hit = song("hit", "The Hit", 1)
        val own = listOf(hit, song("rare", "Rare", 0), song("fav", "Favourite", 50), song("live", "the hit", 70)) +
            (1..30).map { song("s$it", "Song $it", 2) }
        val top = SubsonicRepository.topSongsOf(listOf(hit), own)
        assertEquals(listOf("hit", "fav"), top.take(2).map { it.id })
        assertEquals(20, top.size)
        assertFalse(top.any { it.id == "live" || it.id == "rare" })
    }
}
