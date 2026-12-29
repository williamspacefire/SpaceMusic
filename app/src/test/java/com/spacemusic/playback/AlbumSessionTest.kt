package com.spacemusic.playback

import com.spacemusic.data.model.Song
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AlbumSessionTest {

    private fun song(id: String) = Song(videoId = id, title = id, artist = "Someone", thumbnailUrl = null)

    @Before
    fun start() = AlbumSession.start(AlbumSession.Listening("al", "Album", "Someone", null, listOf(song("1"), song("2"))))

    @After
    fun stop() = AlbumSession.end()

    @Test
    fun `it lasts for the album's tracks and ends at any other`() {
        // Still on what was playing when it was asked for.
        AlbumSession.onTrack("before")
        assertTrue(AlbumSession.isOn)
        AlbumSession.onTrack("1")
        AlbumSession.onTrack("2")
        AlbumSession.onTrack(null)
        assertTrue(AlbumSession.isOn)
        AlbumSession.onTrack("elsewhere")
        assertFalse(AlbumSession.isOn)
    }

    @Test
    fun `the end of the queue is the album's end, and playing again is not`() {
        AlbumSession.onQueueEnded()
        assertEquals("nothing of it had played", false, AlbumSession.state.value?.over)
        AlbumSession.onTrack("2")
        AlbumSession.onQueueEnded()
        assertEquals(true, AlbumSession.state.value?.over)
        AlbumSession.onTrack("1")
        assertEquals(false, AlbumSession.state.value?.over)
    }
}
