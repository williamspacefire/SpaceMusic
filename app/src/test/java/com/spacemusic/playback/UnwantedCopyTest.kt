package com.spacemusic.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which copy in the song cache makes way for the server's. Getting this wrong
 * one way plays the mobile bitrate at home; the other way deletes and
 * downloads the same song again at every play.
 */
class UnwantedCopyTest {

    /** A four-minute FLAC of 30 MB. */
    private fun unwanted(
        length: Long,
        servedKbps: Int?,
        wantedKbps: Int? = null,
        complete: Boolean = true,
        phoneCopyLeads: Boolean = false,
    ) = isUnwantedCopy(length, servedKbps, STORED, 240, wantedKbps, complete, phoneCopyLeads)

    @Test
    fun `a mobile copy makes way for the file on Wi-Fi`() {
        assertTrue(unwanted(length = MEDIUM, servedKbps = 192))
        assertTrue(unwanted(length = MEDIUM, servedKbps = 192, wantedKbps = 320))
    }

    @Test
    fun `an entry older than the record is told by its size`() {
        assertTrue(unwanted(length = MEDIUM, servedKbps = null))
        assertFalse(unwanted(length = STORED, servedKbps = null))
        // Tags edited on the server since: the same song to within a cover.
        assertFalse(unwanted(length = STORED - 400_000, servedKbps = null))
    }

    @Test
    fun `what is as good as the stream stays`() {
        assertFalse(unwanted(length = STORED, servedKbps = 0))
        assertFalse(unwanted(length = STORED, servedKbps = 0, wantedKbps = 192))
        assertFalse(unwanted(length = MEDIUM, servedKbps = 192, wantedKbps = 192))
        // Asked for under a ceiling it was already below, so sent as stored.
        assertFalse(unwanted(length = STORED, servedKbps = 192))
    }

    @Test
    fun `where the phone's copy leads, a whole one always plays`() {
        assertFalse(unwanted(length = MEDIUM, servedKbps = 192, phoneCopyLeads = true))
    }

    @Test
    fun `half a song is only finished in the quality it was begun in`() {
        assertTrue(unwanted(length = STORED, servedKbps = 0, wantedKbps = 192, complete = false, phoneCopyLeads = true))
        assertTrue(unwanted(length = MEDIUM, servedKbps = 192, complete = false))
        assertFalse(unwanted(length = STORED, servedKbps = 0, complete = false))
        assertFalse(unwanted(length = STORED, servedKbps = null, complete = false))
    }

    private companion object {
        const val STORED = 30_000_000L
        const val MEDIUM = 5_800_000L
    }
}
