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
}
