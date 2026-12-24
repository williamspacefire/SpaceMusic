package com.spacemusic.data.stats

import com.spacemusic.data.model.Song
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ListeningRecorderTest {

    private val song = Song(videoId = "one", title = "One", artist = "Band", thumbnailUrl = null)
    private var now = 1_000_000L

    @Before
    @After
    fun clear() = ListeningRecorder.onStopped()

    /** The first tick only starts the clock; every later one adds five seconds. */
    private fun listen(seconds: Int) = repeat(seconds / 5 + 1) {
        now += 5_000
        ListeningRecorder.onSample(song, 200_000, now)
    }

    @Test
    fun `half a track is a play and a skip is not`() {
        listen(20)
        assertFalse(ListeningRecorder.heardOf("one").counted)
        listen(85)
        assertTrue(ListeningRecorder.heardOf("one").counted)
        assertFalse("another track's listening is not this one's", ListeningRecorder.heardOf("two").counted)
        assertEquals("when it began, not now", 1_005_000L, ListeningRecorder.heardOf("one").since)
        assertEquals(200_000L, ListeningRecorder.heardOf("one").length)
        ListeningRecorder.onStopped()
        assertFalse(ListeningRecorder.heardOf("one").counted)
    }

    @Test
    fun `a pause neither adds to a listen nor starts it over`() {
        listen(60)
        ListeningRecorder.onPaused()
        now += 3_600_000
        assertEquals(60_000L, ListeningRecorder.heardOf("one").ms)
        listen(30)
        assertEquals(90_000L, ListeningRecorder.heardOf("one").ms)
        ListeningRecorder.onPaused()
        listen(20)
        assertTrue(ListeningRecorder.heardOf("one").counted)
    }

    @Test
    fun `what is looked at, read, gone back to and turned up is told of the track it happened in`() {
        val song = com.spacemusic.data.model.Song(videoId = "looked", title = "t", artist = "a", thumbnailUrl = null, fromAutoplay = false)
        fun tick(second: Long, volume: Int = 5) = ListeningRecorder.onSample(song, 200_000L, now = 9_000_000L + second * 1000, volume = volume)
        try {
            tick(0)
            ListeningRecorder.playerOnScreen = true
            tick(5)
            ListeningRecorder.lyricsOnScreen = true
            tick(10)
            ListeningRecorder.onAgain("looked")
            ListeningRecorder.onAgain("another")
            assertFalse(ListeningRecorder.heardOf("looked").louder)
            tick(15, volume = 7)
            ListeningRecorder.playerOnScreen = false
            tick(20)
            val heard = ListeningRecorder.heardOf("looked")
            assertEquals(listOf(20_000L, 15_000L, 10_000L), listOf(heard.ms, heard.watched, heard.read))
            assertEquals(1, heard.again)
            assertTrue(heard.louder)
        } finally {
            ListeningRecorder.playerOnScreen = false
            ListeningRecorder.lyricsOnScreen = false
            ListeningRecorder.onStopped()
        }
    }
}
