package com.spacemusic

import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.settings.AudioQuality
import com.spacemusic.data.settings.permits
import com.spacemusic.data.sources.SourceKind
import com.spacemusic.data.sources.SourceResolver
import com.spacemusic.data.sources.StreamRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which sources each streaming ceiling pays for — the rule every playback
 * walk filters on, and the one a lowered ceiling has to take back from
 * whatever was already pinned or found under the old one.
 */
class AudioQualityCeilingTest {

    private val lossless = SourceKind.entries.filter { it.canServeLossless }

    @Test
    fun `lossless asks every source`() {
        SourceKind.entries.forEach { assertTrue(it.name, AudioQuality.LOSSLESS.permits(it)) }
    }

    @Test
    fun `high skips every addon that can serve lossless and keeps JioSaavn`() {
        lossless.filter { it != SourceKind.SUBSONIC }
            .forEach { assertFalse(it.name, AudioQuality.HIGH.permits(it)) }
        assertTrue(AudioQuality.HIGH.permits(SourceKind.JIOSAAVN))
    }

    @Test
    fun `medium and low are the server's rungs alone`() {
        for (ceiling in listOf(AudioQuality.MEDIUM, AudioQuality.LOW)) {
            SourceKind.entries.forEach { kind ->
                assertEquals("$ceiling/$kind", kind == SourceKind.SUBSONIC, ceiling.permits(kind))
            }
        }
    }

    @Test
    fun `the listener's server is asked on every rung, since it transcodes`() {
        AudioQuality.entries.forEach { ceiling ->
            assertTrue("$ceiling", ceiling.permits(SourceKind.SUBSONIC))
        }
    }

    @Test
    fun `each rung is a bitrate to ask the server for, and only lossless asks for the file as it is`() {
        assertEquals(StreamRequest.Lossless, SourceResolver.requestForLibrary(AudioQuality.LOSSLESS))
        assertEquals(StreamRequest.Capped(320), SourceResolver.requestForLibrary(AudioQuality.HIGH))
        assertEquals(StreamRequest.Capped(192), SourceResolver.requestForLibrary(AudioQuality.MEDIUM))
        assertEquals(StreamRequest.Capped(64), SourceResolver.requestForLibrary(AudioQuality.LOW))
    }

    /**
     * High, put to the listener's server, is the same 320 kbps rung it is when
     * streamed. Asked for "your best" it came back as the stored file — the
     * 35MB FLAC that Lossless asks for — because a library server's best is
     * whatever it holds. No other rung and no other source hears it differently.
     */
    @Test
    fun `a high download asks the listener's server for its 320 rung`() {
        assertEquals(
            StreamRequest.Capped(320),
            SourceResolver.forDownloadFrom(SourceKind.SUBSONIC, StreamRequest.Best),
        )
        // Standard's ceiling and Lossless are already the server's own words for it.
        assertEquals(
            StreamRequest.Capped(128),
            SourceResolver.forDownloadFrom(SourceKind.SUBSONIC, StreamRequest.Capped(128)),
        )
        assertEquals(
            StreamRequest.Lossless,
            SourceResolver.forDownloadFrom(SourceKind.SUBSONIC, StreamRequest.Lossless),
        )
        // And every other kind is still asked for its best, whatever that is.
        SourceKind.entries.filter { it != SourceKind.SUBSONIC }.forEach { kind ->
            assertEquals(kind.name, StreamRequest.Best, SourceResolver.forDownloadFrom(kind, StreamRequest.Best))
        }
    }

    @Test
    fun `a lower rung never permits a source a higher one skips`() {
        val rungs = AudioQuality.entries
        for (i in rungs.indices) for (j in i + 1 until rungs.size) {
            SourceKind.entries.forEach { kind ->
                if (rungs[i].permits(kind)) assertTrue("${rungs[j]} / $kind", rungs[j].permits(kind))
            }
        }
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
