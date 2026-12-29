package com.spacemusic.playback

import com.spacemusic.fakePreferences
import com.spacemusic.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * The place in the song is noted every few seconds, in a file apart from the
 * queue's. The two are read back together, and must be of the same queue.
 */
class LastPlayedTest {

    private val queue = fakePreferences()
    private val progress = fakePreferences()

    private fun songs(vararg ids: String) = ids.map { Song(videoId = it, title = it, artist = "", thumbnailUrl = null) }

    @Before
    fun setUp() = LastPlayed.initForTesting(queue, progress)

    @Test
    fun `the place is read back without the queue having been written again`() {
        LastPlayed.saveQueue(songs("a", "b", "c"), index = 0)
        val written = queue.getAll().toMap()
        LastPlayed.savePlaybackState(index = 1, positionMs = 42_000L)
        assertEquals(written, queue.getAll().toMap())
        assertEquals(1 to 42_000L, LastPlayed.load()!!.let { it.index to it.positionMs })
    }

    @Test
    fun `a queue changed around the playing song keeps its place until the next note`() {
        LastPlayed.saveQueue(songs("a", "b"), index = 1)
        LastPlayed.savePlaybackState(index = 1, positionMs = 42_000L)
        LastPlayed.saveQueue(songs("b", "c"), index = 0)
        assertEquals(0 to 42_000L, LastPlayed.load()!!.let { it.index to it.positionMs })
    }

    @Test
    fun `a new queue does not take the old one's place`() {
        LastPlayed.saveQueue(songs("a", "b"), index = 1)
        LastPlayed.savePlaybackState(index = 1, positionMs = 42_000L)
        LastPlayed.saveQueueImmediately(songs("x", "y"), index = 0, positionMs = 0L)
        assertEquals(0 to 0L, LastPlayed.load()!!.let { it.index to it.positionMs })
    }

    @Test
    fun `a place noted by an earlier version is still found`() {
        LastPlayed.saveQueue(songs("a", "b"), index = 1)
        queue.edit().remove("stamp").putInt("index", 1).putLong("position", 7_000L).apply()
        assertEquals(1 to 7_000L, LastPlayed.load()!!.let { it.index to it.positionMs })
    }
}
