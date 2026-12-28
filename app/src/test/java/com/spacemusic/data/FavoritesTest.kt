package com.spacemusic.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FavoritesTest {
    private val starred = setOf("track1")
    private val onDevice = setOf("content://liked")

    private fun favorite(videoId: String, localUri: String? = null) =
        Favorites.decide(videoId, localUri, starred, onDevice)

    @Test
    fun `a library song is a favorite wherever its audio comes from`() {
        assertTrue(favorite("src:home::track1"))
        assertTrue(favorite("src:home::track1", "content://downloaded"))
        assertFalse(favorite("src:home::track2", "content://downloaded"))
    }

    @Test
    fun `a file the server knows nothing of keeps its star on the device`() {
        assertTrue(favorite("content://liked", "content://liked"))
        assertFalse(favorite("content://other", "content://other"))
        assertFalse(favorite("track1", "content://other"))
    }
}
