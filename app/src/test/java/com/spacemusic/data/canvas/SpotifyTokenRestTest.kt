package com.spacemusic.data.canvas

import org.junit.Assert.assertEquals
import org.junit.Test

class SpotifyTokenRestTest {

    @Test
    fun `each failure in a row rests longer, up to six hours`() {
        val minutes = listOf(1, 2, 3, 7, 40).map { SpotifyToken.restAfter(it) / 60_000L }
        assertEquals(listOf(5L, 10L, 20L, 320L, 360L), minutes)
    }
}
