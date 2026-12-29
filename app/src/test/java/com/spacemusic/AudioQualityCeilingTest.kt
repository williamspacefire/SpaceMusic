package com.spacemusic

import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.settings.AudioQuality
import com.spacemusic.data.sources.SourceResolver
import com.spacemusic.data.sources.StreamRequest
import org.junit.Assert.assertEquals
import org.junit.Test

/** What each quality asks of the server, and what it is said to cost. */
class AudioQualityCeilingTest {

    @Test
    fun `each rung is a bitrate to ask the server for, and only lossless asks for the file as it is`() {
        assertEquals(StreamRequest.Lossless, SourceResolver.requestForLibrary(AudioQuality.LOSSLESS))
        (AudioQuality.entries - AudioQuality.LOSSLESS).forEach { quality ->
            assertEquals(StreamRequest.Capped(quality.maxKbps), SourceResolver.requestForLibrary(quality))
        }
        // The four there used to be, under the names they are stored by.
        assertEquals(listOf(64, 192, 320), listOf(AudioQuality.LOW, AudioQuality.MEDIUM, AudioQuality.HIGH).map { it.maxKbps })
    }

    /** Which of two is the thinner is told by their order: a network change, the watch, a copy worth replacing. */
    @Test
    fun `the rungs run from the thinnest to the file itself`() {
        assertEquals(AudioQuality.entries.sortedBy { it.maxKbps }, AudioQuality.entries.toList())
        assertEquals(AudioQuality.LOSSLESS, AudioQuality.entries.last())
    }

    @Test
    fun `a rate costs what it says, and the file itself what it is`() {
        assertEquals(144, AudioQuality.HIGH.megabytesPerHour)
        assertEquals(10, AudioQuality.HIGH.megabytesPerSong)
        assertEquals(2, AudioQuality.LOW.megabytesPerSong)
        assertEquals(null, AudioQuality.LOSSLESS.megabytesPerHour)
        assertEquals(null, AudioQuality.LOSSLESS.megabytesPerSong)
    }

    @Test
    fun `a measured stream falls on the rung that would have carried it`() {
        assertEquals(AudioQuality.KBPS_128, SourceResolver.libraryRenditionOf(127))
        assertEquals(AudioQuality.KBPS_160, SourceResolver.libraryRenditionOf(131))
        assertEquals(AudioQuality.HIGH, SourceResolver.libraryRenditionOf(900))
        assertEquals(null, SourceResolver.libraryRenditionOf(0))
    }

    @Test
    fun `the watch override caps a lossless ceiling`() {
        val wifi = AppSettings.audioQualityWifi.value
        val metered = AppSettings.meteredConnection.value
        val override = AppSettings.streamCeilingOverride.value
        try {
            AppSettings.meteredConnection.value = false
            AppSettings.audioQualityWifi.value = AudioQuality.LOSSLESS
            AppSettings.streamCeilingOverride.value = AudioQuality.MEDIUM
            assertEquals(AudioQuality.MEDIUM, AppSettings.effectiveAudioQuality)
            AppSettings.audioQualityWifi.value = AudioQuality.LOW
            assertEquals(AudioQuality.LOW, AppSettings.effectiveAudioQuality)
        } finally {
            AppSettings.audioQualityWifi.value = wifi
            AppSettings.meteredConnection.value = metered
            AppSettings.streamCeilingOverride.value = override
        }
    }
}
